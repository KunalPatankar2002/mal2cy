package com.mal2cy.service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import okhttp3.FormBody;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Logs in to Crunchyroll the way its Android TV app does: a one-time activation code
 * entered at crunchyroll.com/activate yields a refresh token. The access token it
 * gives is kept and reused until it is about to expire; only then is the refresh
 * token used, and only one refresh runs at a time. If Crunchyroll returns a new
 * refresh token it is saved before anything else happens. If Crunchyroll rejects the
 * refresh token, the login is marked as needing re-activation and is not tried again,
 * so a dead login is never hammered day after day.
 */
@Service
public class CrunchyrollTvAuthService {

    private static final Logger log = LoggerFactory.getLogger(CrunchyrollTvAuthService.class);

    static final String REFRESH_TOKEN_KEY = "crunchyrollTvRefreshToken";
    static final String DEVICE_ID_KEY = "crunchyrollTvDeviceId";
    static final String ACTIVATED_AT_KEY = "crunchyrollTvActivatedAt";
    static final String REJECTED_AT_KEY = "crunchyrollTvRejectedAt";
    static final String REJECTED_REASON_KEY = "crunchyrollTvRejectedReason";
    static final String REMINDED_AT_KEY = "crunchyrollTvReminderSentAt";
    public static final String ACTIVATION_URL = "https://www.crunchyroll.com/activate";
    public static final String ACTIVATION_PATH = "/auth/crunchyroll/activate";

    private static final long POLL_INTERVAL_SECONDS = 5;
    private static final Duration EXPIRY_MARGIN = Duration.ofSeconds(60);
    private static final Duration REMINDER_INTERVAL = Duration.ofDays(7);

    @Autowired
    private OkHttpClient okHttpClient;

    @Autowired
    private AuthTokenStore authTokenStore;

    @Autowired(required = false)
    private NotificationService notificationService;

    @Value("${app.crunchyroll.base-url}")
    private String baseUrl;

    @Value("${app.crunchyroll.auth-url}")
    private String authUrl;

    @Value("${app.crunchyroll.device-code-url:/auth/v1/device/code}")
    private String deviceCodeUrl;

    @Value("${app.crunchyroll.device-token-url:/auth/v1/device/token}")
    private String deviceTokenUrl;

    @Value("${app.crunchyroll.account-url:/accounts/v1/me}")
    private String accountUrl;

    @Value("${app.crunchyroll.tv-client-auth}")
    private String tvClientAuth;

    @Value("${app.crunchyroll.tv-user-agent}")
    private String tvUserAgent;

    @Value("${app.crunchyroll.tv-device-name:mal2cy}")
    private String tvDeviceName;

    @Value("${app.public-url:http://localhost:8080}")
    private String publicUrl;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "crunchyroll-activation");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Activation activation;

    private String cachedAccessToken;
    private String cachedAccountId;
    private Instant cachedExpiresAt;

    public record TokenResult(String accessToken, String accountId) {
    }

    public record Activation(String userCode, Instant expiresAt, String status, String message) {
    }

    public boolean isActivated() {
        return !isBlank(authTokenStore.loadValue(REFRESH_TOKEN_KEY));
    }

    /**
     * True when a TV login was set up once but Crunchyroll has since rejected it, so
     * the activation has to be done again.
     */
    public boolean needsReactivation() {
        return !isActivated() && !isBlank(authTokenStore.loadValue(REJECTED_AT_KEY));
    }

    public String activationLink() {
        return publicUrl.replaceAll("/+$", "") + ACTIVATION_PATH;
    }

    /**
     * Returns a usable access token: the cached one while it is still valid, otherwise
     * a fresh one from the saved refresh token.
     */
    public synchronized TokenResult getToken() throws IOException {
        if (cachedAccessToken != null && cachedExpiresAt != null
                && Instant.now().isBefore(cachedExpiresAt.minus(EXPIRY_MARGIN))) {
            return new TokenResult(cachedAccessToken, cachedAccountId);
        }
        return refresh();
    }

    /**
     * Forgets the cached access token, for when Crunchyroll answered 401 with it.
     */
    public synchronized void invalidateAccessToken() {
        cachedAccessToken = null;
        cachedExpiresAt = null;
    }

    /**
     * Starts a new activation (or returns the one still waiting for the code to be
     * entered) and polls Crunchyroll in the background until it completes or expires.
     */
    public synchronized Activation startActivation() throws IOException {
        Activation current = activation;
        if (current != null && "pending".equals(current.status()) && Instant.now().isBefore(current.expiresAt())) {
            return current;
        }

        String deviceId = UUID.randomUUID().toString();
        JsonNode code;
        try (Response response = okHttpClient.newCall(tvRequest(deviceCodeUrl)
                .post(new FormBody.Builder().build())
                .build()).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new IOException("Crunchyroll activation code request failed: HTTP " + response.code() + " " + body);
            }
            code = objectMapper.readTree(body);
        }

        String deviceCode = code.path("device_code").asText(null);
        String userCode = code.path("user_code").asText(null);
        if (isBlank(deviceCode) || isBlank(userCode)) {
            throw new IOException("Crunchyroll activation code response was missing device_code or user_code");
        }

        Instant expiresAt = Instant.now().plusSeconds(code.path("expires_in").asLong(300));
        activation = new Activation(userCode, expiresAt, "pending", null);
        log.info("Crunchyroll activation started; enter code {} at {} before {}", userCode, ACTIVATION_URL, expiresAt);
        poller.schedule(() -> pollActivation(deviceCode, deviceId, expiresAt), POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        return activation;
    }

    public Activation getActivation() {
        return activation;
    }

    private void pollActivation(String deviceCode, String deviceId, Instant expiresAt) {
        try {
            TokenResult result = pollDeviceToken(deviceCode, deviceId);
            if (result != null) {
                activation = new Activation(activation.userCode(), expiresAt, "activated", null);
                log.info("Crunchyroll activation completed for account_id={}", result.accountId());
                if (notificationService != null) {
                    notificationService.notifyInfo("mal2cy: Crunchyroll login is set up",
                            "Crunchyroll accepted the activation. The nightly sync will use this login from now on.");
                }
                return;
            }
            if (Instant.now().isAfter(expiresAt)) {
                activation = new Activation(activation.userCode(), expiresAt, "expired", "The code expired before it was entered.");
                log.warn("Crunchyroll activation code expired before it was entered");
                return;
            }
            poller.schedule(() -> pollActivation(deviceCode, deviceId, expiresAt), POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            activation = new Activation(activation.userCode(), expiresAt, "failed", e.getMessage());
            log.error("Crunchyroll activation failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Polls once for the tokens behind an activation code. Returns null while the code
     * has not been entered yet; saves the refresh token once it has.
     */
    public TokenResult pollDeviceToken(String deviceCode, String deviceId) throws IOException {
        String json = objectMapper.writeValueAsString(Map.of("device_code", deviceCode));
        try (Response response = okHttpClient.newCall(tvRequest(deviceTokenUrl)
                .header("Accept", "application/json")
                .post(RequestBody.create(json, MediaType.parse("application/json")))
                .build()).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (response.code() == 204 || body.contains("authorization_pending")) {
                return null;
            }
            if (!response.isSuccessful()) {
                throw new IOException("Crunchyroll activation failed: HTTP " + response.code() + " " + body);
            }
            JsonNode tokens = objectMapper.readTree(body);
            String refreshToken = tokens.path("refresh_token").asText(null);
            if (isBlank(refreshToken)) {
                throw new IOException("Crunchyroll activation response had no refresh_token");
            }
            Map<String, String> values = new HashMap<>();
            values.put(REFRESH_TOKEN_KEY, refreshToken);
            values.put(DEVICE_ID_KEY, deviceId);
            values.put(ACTIVATED_AT_KEY, Instant.now().toString());
            values.put(REJECTED_AT_KEY, null);
            values.put(REJECTED_REASON_KEY, null);
            values.put(REMINDED_AT_KEY, null);
            authTokenStore.saveValues(values);
            synchronized (this) {
                return cacheTokens(tokens);
            }
        }
    }

    /**
     * Exchanges the saved refresh token for a new access token. Most callers want
     * {@link #getToken()}, which only does this once the cached token is about to expire.
     */
    public synchronized TokenResult refresh() throws IOException {
        String refreshToken = authTokenStore.loadValue(REFRESH_TOKEN_KEY);
        String deviceId = authTokenStore.loadValue(DEVICE_ID_KEY);
        if (isBlank(refreshToken)) {
            throw needsReactivation()
                    ? new CrunchyrollLoginRequiredException("Crunchyroll rejected the saved TV login; activate again at " + activationLink())
                    : new IOException("Crunchyroll TV login is not activated");
        }
        if (isBlank(deviceId)) {
            deviceId = UUID.randomUUID().toString();
            authTokenStore.saveValue(DEVICE_ID_KEY, deviceId);
        }

        JsonNode tokens;
        try (Response response = okHttpClient.newCall(tvRequest(authUrl)
                .post(new FormBody.Builder()
                        .add("refresh_token", refreshToken)
                        .add("grant_type", "refresh_token")
                        .add("scope", "offline_access")
                        .add("device_id", deviceId)
                        .add("device_name", tvDeviceName)
                        .add("device_type", "ANDROIDTV")
                        .build())
                .build()).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                if (isRejectedLogin(response.code(), body)) {
                    markRejected("HTTP " + response.code() + " " + body);
                    throw new CrunchyrollLoginRequiredException("Crunchyroll rejected the saved TV login (HTTP "
                            + response.code() + " " + body + "); activate again at " + activationLink());
                }
                throw new IOException("Crunchyroll TV token refresh failed: HTTP " + response.code() + " " + body);
            }
            tokens = objectMapper.readTree(body);
        }

        String rotated = tokens.path("refresh_token").asText(null);
        boolean didRotate = !isBlank(rotated) && !rotated.equals(refreshToken);
        if (didRotate) {
            // Save first: the old token may already be dead on Crunchyroll's side.
            authTokenStore.saveValue(REFRESH_TOKEN_KEY, rotated);
        }
        log.info("Crunchyroll TV login refreshed (refresh token {}, login activated {} ago)",
                didRotate ? "rotated and saved" : "unchanged", describeAge(authTokenStore.loadValue(ACTIVATED_AT_KEY)));
        return cacheTokens(tokens);
    }

    /**
     * Sends a reminder that the login needs re-activation, at most once a week.
     */
    public void remindIfDue() {
        if (notificationService == null || !needsReactivation()) {
            return;
        }
        Instant last = parseInstant(authTokenStore.loadValue(REMINDED_AT_KEY));
        if (last != null && Instant.now().isBefore(last.plus(REMINDER_INTERVAL))) {
            return;
        }
        sendReactivationNotice("Crunchyroll sync is still paused until the login is activated again.");
    }

    private void markRejected(String reason) {
        invalidateAccessToken();
        Map<String, String> values = new HashMap<>();
        values.put(REFRESH_TOKEN_KEY, null);
        values.put(REJECTED_AT_KEY, Instant.now().toString());
        values.put(REJECTED_REASON_KEY, reason);
        try {
            authTokenStore.saveValues(values);
        } catch (IOException e) {
            log.error("Could not record that the Crunchyroll TV login was rejected: {}", e.getMessage());
        }
        log.error("Crunchyroll rejected the saved TV login ({}); it was activated {} ago. "
                + "Crunchyroll sync is paused until it is activated again at {}",
                reason, describeAge(authTokenStore.loadValue(ACTIVATED_AT_KEY)), activationLink());
        sendReactivationNotice("Crunchyroll stopped accepting mal2cy's saved login, so the sync is paused. "
                + "Nothing will retry it until you activate again.");
    }

    private void sendReactivationNotice(String lead) {
        if (notificationService == null) {
            return;
        }
        String link = activationLink();
        notificationService.notifyFailure("mal2cy: Crunchyroll login needs re-activation",
                lead + " Tap to open " + link + ", then enter the code it shows at " + ACTIVATION_URL + ".",
                link);
        try {
            authTokenStore.saveValue(REMINDED_AT_KEY, Instant.now().toString());
        } catch (IOException e) {
            log.warn("Could not record the re-activation reminder: {}", e.getMessage());
        }
    }

    private static boolean isRejectedLogin(int code, String body) {
        return (code == 400 || code == 401) && body != null
                && (body.contains("invalid_grant") || body.contains("invalid_token"));
    }

    private TokenResult cacheTokens(JsonNode json) throws IOException {
        String accessToken = json.path("access_token").asText(null);
        if (isBlank(accessToken)) {
            throw new IOException("Crunchyroll token response was missing access_token");
        }

        String accountId = json.path("account_id").asText(null);
        if (isBlank(accountId)) {
            accountId = cachedAccountId != null ? cachedAccountId : fetchAccountId(accessToken);
        }

        cachedAccessToken = accessToken;
        cachedAccountId = accountId;
        cachedExpiresAt = Instant.now().plusSeconds(json.path("expires_in").asLong(300));
        return new TokenResult(accessToken, accountId);
    }

    private String fetchAccountId(String accessToken) throws IOException {
        try (Response response = okHttpClient.newCall(new Request.Builder()
                .url(baseUrl + accountUrl)
                .header("Authorization", "Bearer " + accessToken)
                .header("User-Agent", tvUserAgent)
                .get()
                .build()).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Crunchyroll account lookup failed: HTTP " + response.code());
            }
            return objectMapper.readTree(response.body().string()).path("account_id").asText(null);
        }
    }

    private Request.Builder tvRequest(String path) {
        return new Request.Builder()
                .url(baseUrl + path)
                .header("Authorization", "Basic " + tvClientAuth)
                .header("User-Agent", tvUserAgent);
    }

    private static String describeAge(String isoInstant) {
        Instant since = parseInstant(isoInstant);
        if (since == null) {
            return "an unknown time";
        }
        Duration age = Duration.between(since, Instant.now());
        return age.toDays() > 0 ? age.toDays() + " day(s)" : age.toHours() + " hour(s)";
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
