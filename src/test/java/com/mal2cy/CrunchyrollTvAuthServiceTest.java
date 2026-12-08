package com.mal2cy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.mal2cy.service.AuthTokenStore;
import com.mal2cy.service.CrunchyrollLoginRequiredException;
import com.mal2cy.service.CrunchyrollService;
import com.mal2cy.service.CrunchyrollTvAuthService;
import com.mal2cy.service.NotificationService;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

class CrunchyrollTvAuthServiceTest {

    private final OkHttpClient client = mock(OkHttpClient.class);
    private final Call call = mock(Call.class);
    private final AuthTokenStore authTokenStore = mock(AuthTokenStore.class);
    private final NotificationService notificationService = mock(NotificationService.class);

    @Test
    void pollReturnsNullWhileCodeIsNotEnteredYet() throws Exception {
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(204, ""));

        assertNull(newTvService().pollDeviceToken("device-code", "device-1"));
        verify(authTokenStore, never()).saveValue(anyString(), anyString());
    }

    @Test
    void pollSavesRefreshTokenAndDeviceIdOnceActivated() throws Exception {
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(200,
                "{\"access_token\":\"access\",\"refresh_token\":\"refresh-1\",\"account_id\":\"acc\"}"));

        CrunchyrollTvAuthService.TokenResult result = newTvService().pollDeviceToken("device-code", "device-1");

        assertEquals("access", result.accessToken());
        assertEquals("acc", result.accountId());
        verify(authTokenStore).saveValues(argThat((Map<String, String> values) ->
                "refresh-1".equals(values.get("crunchyrollTvRefreshToken"))
                        && "device-1".equals(values.get("crunchyrollTvDeviceId"))
                        && values.get("crunchyrollTvActivatedAt") != null
                        && values.containsKey("crunchyrollTvRejectedAt") && values.get("crunchyrollTvRejectedAt") == null));
        verify(client).newCall(argThat(request -> request.url().toString().endsWith("/auth/v1/device/token")
                && "Basic tv-client".equals(request.header("Authorization"))));
    }

    @Test
    void refreshUsesSavedTokenAndSavesTheRotatedOne() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRefreshToken")).thenReturn("refresh-1");
        when(authTokenStore.loadValue("crunchyrollTvDeviceId")).thenReturn("device-1");
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute())
                .thenReturn(response(200, "{\"access_token\":\"access\",\"refresh_token\":\"refresh-2\"}"))
                .thenReturn(response(200, "{\"account_id\":\"acc-from-me\"}"));

        CrunchyrollTvAuthService.TokenResult result = newTvService().refresh();

        assertEquals("acc-from-me", result.accountId());
        verify(authTokenStore).saveValue("crunchyrollTvRefreshToken", "refresh-2");
        verify(client).newCall(argThat(request -> {
            String body = readBody(request);
            return body.contains("grant_type=refresh_token") && body.contains("refresh_token=refresh-1")
                    && body.contains("device_id=device-1") && body.contains("device_type=ANDROIDTV");
        }));
    }

    @Test
    void refreshFailsWithoutActivation() {
        assertThrows(IOException.class, () -> newTvService().refresh());
    }

    @Test
    void getTokenReusesTheAccessTokenUntilItIsAboutToExpire() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRefreshToken")).thenReturn("refresh-1");
        when(authTokenStore.loadValue("crunchyrollTvDeviceId")).thenReturn("device-1");
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(200,
                "{\"access_token\":\"access\",\"expires_in\":300,\"account_id\":\"acc\"}"));

        CrunchyrollTvAuthService service = newTvService();
        service.getToken();
        service.getToken();
        CrunchyrollTvAuthService.TokenResult result = service.getToken();

        assertEquals("access", result.accessToken());
        verify(client, times(1)).newCall(any(Request.class));
        verify(authTokenStore, never()).saveValue(org.mockito.ArgumentMatchers.eq("crunchyrollTvRefreshToken"), anyString());
    }

    @Test
    void getTokenRefreshesAgainAfterA401() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRefreshToken")).thenReturn("refresh-1");
        when(authTokenStore.loadValue("crunchyrollTvDeviceId")).thenReturn("device-1");
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute())
                .thenReturn(response(200, "{\"access_token\":\"a1\",\"expires_in\":300,\"account_id\":\"acc\"}"))
                .thenReturn(response(200, "{\"access_token\":\"a2\",\"expires_in\":300,\"account_id\":\"acc\"}"));

        CrunchyrollTvAuthService service = newTvService();
        service.getToken();
        service.invalidateAccessToken();

        assertEquals("a2", service.getToken().accessToken());
    }

    @Test
    void rejectedRefreshTokenIsDroppedNotifiedOnceAndNeverRetried() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRefreshToken")).thenReturn("refresh-1");
        when(authTokenStore.loadValue("crunchyrollTvDeviceId")).thenReturn("device-1");
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(400,
                "{\"code\":\"auth.obtain_access_token.oauth2_error\",\"error\":\"invalid_grant\"}"));

        assertThrows(CrunchyrollLoginRequiredException.class, () -> newTvService().refresh());

        verify(authTokenStore).saveValues(argThat((Map<String, String> values) ->
                values.containsKey("crunchyrollTvRefreshToken") && values.get("crunchyrollTvRefreshToken") == null
                        && values.get("crunchyrollTvRejectedAt") != null));
        verify(notificationService, times(1)).notifyFailure(anyString(), anyString(),
                org.mockito.ArgumentMatchers.eq("http://pi.local:8080/auth/crunchyroll/activate"));
    }

    @Test
    void temporaryFailureKeepsTheSavedLogin() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRefreshToken")).thenReturn("refresh-1");
        when(authTokenStore.loadValue("crunchyrollTvDeviceId")).thenReturn("device-1");
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(503, "upstream unavailable"));

        IOException error = assertThrows(IOException.class, () -> newTvService().refresh());

        assertEquals(false, error instanceof CrunchyrollLoginRequiredException);
        verify(authTokenStore, never()).saveValues(any());
        verify(notificationService, never()).notifyFailure(anyString(), anyString(), anyString());
    }

    @Test
    void weeklyReminderIsNotRepeatedWithinAWeek() throws Exception {
        when(authTokenStore.loadValue("crunchyrollTvRejectedAt")).thenReturn("2026-11-13T18:30:00Z");
        when(authTokenStore.loadValue("crunchyrollTvReminderSentAt")).thenReturn(java.time.Instant.now().minusSeconds(3600).toString());

        newTvService().remindIfDue();

        verify(notificationService, never()).notifyFailure(anyString(), anyString(), anyString());
    }

    @Test
    void crunchyrollLoginPrefersActivatedTvLogin() throws Exception {
        CrunchyrollTvAuthService tvAuthService = mock(CrunchyrollTvAuthService.class);
        when(tvAuthService.isActivated()).thenReturn(true);
        when(tvAuthService.getToken()).thenReturn(new CrunchyrollTvAuthService.TokenResult("tv-access", "acc"));

        CrunchyrollService service = newCrunchyrollService(tvAuthService);
        service.authenticate();

        assertEquals("tv-access", service.getAccessToken());
        verify(client, never()).newCall(any(Request.class));
    }

    @Test
    void crunchyrollLoginDoesNotFallBackToCookieWhenTvLoginIsRejected() throws Exception {
        CrunchyrollTvAuthService tvAuthService = mock(CrunchyrollTvAuthService.class);
        when(tvAuthService.isActivated()).thenReturn(true);
        when(tvAuthService.getToken()).thenThrow(new CrunchyrollLoginRequiredException("invalid_grant"));

        CrunchyrollService service = newCrunchyrollService(tvAuthService);

        assertThrows(CrunchyrollLoginRequiredException.class, service::authenticate);
        verify(client, never()).newCall(any(Request.class));
    }

    @Test
    void crunchyrollLoginStopsWithoutAnyRequestWhileReactivationIsNeeded() {
        CrunchyrollTvAuthService tvAuthService = mock(CrunchyrollTvAuthService.class);
        when(tvAuthService.isActivated()).thenReturn(false);
        when(tvAuthService.needsReactivation()).thenReturn(true);

        CrunchyrollService service = newCrunchyrollService(tvAuthService);

        assertThrows(CrunchyrollLoginRequiredException.class, service::getWatchlist);
        verify(client, never()).newCall(any(Request.class));
    }

    @Test
    void crunchyrollLoginUsesCookieWhenNeverActivated() throws Exception {
        CrunchyrollTvAuthService tvAuthService = mock(CrunchyrollTvAuthService.class);
        when(client.newCall(any(Request.class))).thenReturn(call);
        when(call.execute()).thenReturn(response(200, "{\"access_token\":\"cookie-access\",\"account_id\":\"acc\"}"));

        CrunchyrollService service = newCrunchyrollService(tvAuthService);
        service.authenticate();

        assertEquals("cookie-access", service.getAccessToken());
        verify(client).newCall(argThat(request -> "etp_rt=cookie".equals(request.header("Cookie"))));
    }

    private CrunchyrollTvAuthService newTvService() {
        CrunchyrollTvAuthService service = new CrunchyrollTvAuthService();
        ReflectionTestUtils.setField(service, "okHttpClient", client);
        ReflectionTestUtils.setField(service, "authTokenStore", authTokenStore);
        ReflectionTestUtils.setField(service, "baseUrl", "https://cr.example.test");
        ReflectionTestUtils.setField(service, "authUrl", "/auth/v1/token");
        ReflectionTestUtils.setField(service, "deviceCodeUrl", "/auth/v1/device/code");
        ReflectionTestUtils.setField(service, "deviceTokenUrl", "/auth/v1/device/token");
        ReflectionTestUtils.setField(service, "accountUrl", "/accounts/v1/me");
        ReflectionTestUtils.setField(service, "tvClientAuth", "tv-client");
        ReflectionTestUtils.setField(service, "tvUserAgent", "Crunchyroll/ANDROIDTV");
        ReflectionTestUtils.setField(service, "tvDeviceName", "mal2cy");
        ReflectionTestUtils.setField(service, "publicUrl", "http://pi.local:8080/");
        ReflectionTestUtils.setField(service, "notificationService", notificationService);
        return service;
    }

    private CrunchyrollService newCrunchyrollService(CrunchyrollTvAuthService tvAuthService) {
        CrunchyrollService service = new CrunchyrollService();
        ReflectionTestUtils.setField(service, "okHttpClient", client);
        ReflectionTestUtils.setField(service, "tvAuthService", tvAuthService);
        ReflectionTestUtils.setField(service, "baseUrl", "https://cr.example.test");
        ReflectionTestUtils.setField(service, "authUrl", "/auth");
        ReflectionTestUtils.setField(service, "clientId", "client");
        ReflectionTestUtils.setField(service, "deviceId", "device");
        ReflectionTestUtils.setField(service, "etpRt", "cookie");
        ReflectionTestUtils.setField(service, "deviceType", "Chrome on Chrome OS");
        return service;
    }

    private static Response response(int code, String body) {
        return new Response.Builder()
                .request(new Request.Builder().url("https://cr.example.test").build())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("status")
                .body(ResponseBody.create(body, okhttp3.MediaType.parse("application/json")))
                .build();
    }

    private static String readBody(Request request) {
        okio.Buffer buffer = new okio.Buffer();
        try {
            if (request.body() != null) {
                request.body().writeTo(buffer);
            }
            return buffer.readUtf8();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
