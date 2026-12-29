package com.mal2cy.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

@Service
public class MalService {

    @Autowired
    private OkHttpClient okHttpClient;

    @Value("${app.mal.base-url}")
    private String baseUrl;

    @Value("${app.mal.token-url}")
    private String tokenUrl;

    @Value("${app.mal.client-id}")
    private String clientId;

    @Value("${app.mal.client-secret}")
    private String clientSecret;

    @Value("${app.credentials.mal-access-token}")
    private String accessToken;

    @Value("${app.credentials.mal-refresh-token}")
    private String refreshToken;

    @Autowired
    private AuthTokenStore authTokenStore;

    @Value("${app.mal.search-min-interval-millis:1000}")
    private long searchMinIntervalMillis = 1000;

    private static final int SEARCH_MAX_ATTEMPTS = 3;
    // MAL rejects a search query longer than 64 characters (and shorter than 3) with HTTP 400.
    private static final int SEARCH_MAX_QUERY_LENGTH = 64;
    private static final int SEARCH_MIN_QUERY_LENGTH = 3;
    private static final Logger log = LoggerFactory.getLogger(MalService.class);

    private long lastSearchRequestMillis;

    // Set when a search could not reach MAL, so the rest of the run fails fast instead of
    // waiting out a connect timeout for every title. Cleared at the start of each sync.
    private volatile String searchUnreachableReason;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // MAL's API leaves out every title it rates "gray" (such as Spy x Family Season 2)
    // unless a request sets nsfw=true, both from the user's own list and from search.

    /**
     * Fetches the authenticated MAL anime list together with title alternatives,
     * current status, watched episode count, and total episode count.
     */
    public List<Map<String, Object>> getAnimeList() throws IOException {
        String url = baseUrl + "/users/@me/animelist?fields=alternative_titles,list_status,num_episodes&limit=1000&nsfw=true";
        ensureTokensLoaded();
        Request.Builder builder = new Request.Builder()
                .url(url)
                .get();

        try (Response response = executeAuthorized(builder)) {
            if (!response.isSuccessful()) {
                throw new IOException("Get MAL list failed: " + response);
            }

            JsonNode json = objectMapper.readTree(response.body().string());
            List<Map<String, Object>> entries = new ArrayList<>();
            for (JsonNode item : json.get("data")) {
                JsonNode node = item.get("node");
                Map<String, Object> entry = new HashMap<>();
                entry.put("malId", node.get("id").asText());
                entry.put("title", node.get("title").asText());
                entry.put("status", item.get("list_status").get("status").asText());
                entry.put("watchedEpisodes", item.get("list_status").path("num_episodes_watched").asInt(0));
                entry.put("totalEpisodes", node.path("num_episodes").asInt(0));
                entry.put("titleCandidates", buildTitleCandidates(node));
                entries.add(entry);
            }
            return entries;
        }
    }

    public void updateAnimeStatus(String malId, String status) throws IOException {
        updateAnimeProgress(malId, null, status);
    }

    /**
     * Updates MAL watched episode progress and status in a single request.
     */
    public void updateAnimeProgress(String malId, Integer watchedEpisodes, String status) throws IOException {
        String url = baseUrl + "/anime/" + malId + "/my_list_status";
        FormBody.Builder bodyBuilder = new FormBody.Builder();
        if (!isBlank(status)) {
            bodyBuilder.add("status", status);
        }
        if (watchedEpisodes != null) {
            bodyBuilder.add("num_watched_episodes", String.valueOf(watchedEpisodes));
        }
        RequestBody body = bodyBuilder.build();

        ensureTokensLoaded();
        Request.Builder builder = new Request.Builder()
                .url(url)
                .patch(body)
                .addHeader("Content-Type", "application/x-www-form-urlencoded");

        try (Response response = executeAuthorized(builder)) {
            if (!response.isSuccessful()) {
                throw new IOException("Update MAL progress failed: " + response);
            }
        }
    }

    /**
     * Forgets an earlier "MAL search unreachable" failure. Called at the start of each sync.
     */
    public void resetSearchAvailability() {
        searchUnreachableReason = null;
    }

    /**
     * Searches MAL for a title and returns the id of a result whose main, English, Japanese
     * or alternative title matches it. Requests are spaced out and retried on 429 and 5xx,
     * so a throttled lookup is not mistaken for a miss. A network failure is thrown, and
     * later searches in the same run fail at once with the same reason.
     */
    public String findMalIdByTitle(String title) throws IOException {
        if (isBlank(title)) {
            return null;
        }
        String query = searchQuery(title);
        if (query.length() < SEARCH_MIN_QUERY_LENGTH) {
            log.info("Skipping MAL search for title='{}' because it is too short to search", title);
            return null;
        }
        if (searchUnreachableReason != null) {
            throw new IOException("MAL search unreachable earlier in this run: " + searchUnreachableReason);
        }

        HttpUrl url = HttpUrl.parse(baseUrl + "/anime").newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("limit", "10")
                .addQueryParameter("fields", "alternative_titles")
                .addQueryParameter("nsfw", "true")
                .build();
        String wanted = TitleMatcher.normalize(title);
        ensureTokensLoaded();

        for (int attempt = 1; attempt <= SEARCH_MAX_ATTEMPTS; attempt++) {
            waitForSearchSlot();
            try (Response response = executeAuthorized(new Request.Builder().url(url).get())) {
                if (response.code() == 429 || response.code() >= 500) {
                    log.warn("MAL search for title='{}' returned HTTP {} (attempt {}/{})",
                            title, response.code(), attempt, SEARCH_MAX_ATTEMPTS);
                    sleep(searchMinIntervalMillis * attempt * 2);
                    continue;
                }
                if (!response.isSuccessful()) {
                    log.warn("MAL search for title='{}' failed with HTTP {}", title, response.code());
                    return null;
                }

                JsonNode data = objectMapper.readTree(response.body().string()).path("data");
                for (JsonNode item : data) {
                    JsonNode node = item.path("node");
                    if (searchResultTitles(node).stream().map(TitleMatcher::normalize).anyMatch(wanted::equals)) {
                        return node.path("id").asText(null);
                    }
                }
                log.info("MAL search returned {} result(s) for title='{}' but none had a matching title", data.size(), title);
                return null;
            } catch (IOException e) {
                searchUnreachableReason = e.getMessage();
                throw e;
            }
        }

        log.warn("MAL search for title='{}' gave up after {} attempts", title, SEARCH_MAX_ATTEMPTS);
        return null;
    }

    /**
     * Cuts the title to MAL's query limit at a word boundary. The full title is still
     * what a result has to match.
     */
    public static String searchQuery(String title) {
        String query = title.trim();
        if (query.length() <= SEARCH_MAX_QUERY_LENGTH) {
            return query;
        }
        String cut = query.substring(0, SEARCH_MAX_QUERY_LENGTH);
        int lastSpace = cut.lastIndexOf(' ');
        if (lastSpace >= SEARCH_MIN_QUERY_LENGTH) {
            cut = cut.substring(0, lastSpace);
        }
        return cut.replaceAll("[\\s\\p{Punct}]+$", "");
    }

    private List<String> searchResultTitles(JsonNode node) {
        List<String> titles = new ArrayList<>();
        titles.add(node.path("title").asText(""));
        JsonNode alternativeTitles = node.path("alternative_titles");
        titles.add(alternativeTitles.path("en").asText(""));
        titles.add(alternativeTitles.path("ja").asText(""));
        for (JsonNode synonym : alternativeTitles.path("synonyms")) {
            titles.add(synonym.asText(""));
        }
        return titles;
    }

    private synchronized void waitForSearchSlot() {
        long waitMillis = lastSearchRequestMillis + searchMinIntervalMillis - System.currentTimeMillis();
        if (waitMillis > 0) {
            sleep(waitMillis);
        }
        lastSearchRequestMillis = System.currentTimeMillis();
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Response executeAuthorized(Request.Builder builder) throws IOException {
        Response response = okHttpClient.newCall(withAccessToken(builder).build()).execute();
        if (response.code() != 401) {
            return response;
        }

        response.close();
        refreshAccessToken();
        return okHttpClient.newCall(withAccessToken(builder).build()).execute();
    }

    private Request.Builder withAccessToken(Request.Builder builder) {
        return builder.header("Authorization", "Bearer " + accessToken);
    }

    private synchronized void ensureTokensLoaded() {
        Map<String, String> persistedTokens = authTokenStore.loadTokens();
        if (isBlank(accessToken)) {
            accessToken = persistedTokens.get("malAccessToken");
        }
        if (isBlank(refreshToken)) {
            refreshToken = persistedTokens.get("malRefreshToken");
        }
    }

    private synchronized void refreshAccessToken() throws IOException {
        ensureTokensLoaded();
        if (isBlank(refreshToken)) {
            throw new IOException("MAL access token expired and no refresh token is configured.");
        }
        if (isBlank(clientId) || isBlank(clientSecret)) {
            throw new IOException("MAL client configuration is missing. Set MAL_CLIENT_ID and MAL_CLIENT_SECRET.");
        }

        RequestBody body = new FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .add("client_id", clientId)
                .add("client_secret", clientSecret)
                .build();

        Request request = new Request.Builder()
                .url(tokenUrl)
                .addHeader("Content-Type", "application/x-www-form-urlencoded")
                .post(body)
                .build();

        try (Response response = okHttpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("Refresh MAL token failed: " + response);
            }

            JsonNode json = objectMapper.readTree(response.body().string());
            accessToken = json.get("access_token").asText();
            if (json.hasNonNull("refresh_token")) {
                refreshToken = json.get("refresh_token").asText();
            }
            authTokenStore.saveMalTokens(accessToken, refreshToken);
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private List<String> buildTitleCandidates(JsonNode node) {
        Set<String> titles = new LinkedHashSet<>();
        JsonNode alternativeTitles = node.path("alternative_titles");

        addTitleIfPresent(titles, alternativeTitles.path("en").asText(null));
        addTitleIfPresent(titles, node.path("title").asText(null));

        for (JsonNode synonym : alternativeTitles.path("synonyms")) {
            addTitleIfPresent(titles, synonym.asText(null));
        }

        return new ArrayList<>(titles);
    }

    private void addTitleIfPresent(Set<String> titles, String title) {
        if (!isBlank(title)) {
            titles.add(title.trim());
        }
    }
}
