package com.mal2cy.service;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Keeps saved logins (MAL tokens, the Crunchyroll TV refresh token) in a small JSON
 * file. Writes go to a temporary file that then replaces the old one, so a crash or a
 * full disk can never leave a half-written file, and a file that cannot be read is
 * never overwritten (that would silently throw away the saved logins).
 */
@Component
public class AuthTokenStore {

    private static final Logger log = LoggerFactory.getLogger(AuthTokenStore.class);

    private static final TypeReference<Map<String, String>> TOKEN_MAP_TYPE = new TypeReference<>() {
    };

    private final Path tokenStorePath;
    private final ObjectMapper objectMapper;

    public AuthTokenStore(@Value("${app.auth.token-store-path:./data/auth-tokens.json}") String tokenStorePath,
            ObjectMapper objectMapper) {
        this.tokenStorePath = Path.of(tokenStorePath);
        this.objectMapper = objectMapper;
    }

    public synchronized Map<String, String> loadTokens() {
        try {
            return readState();
        } catch (IOException e) {
            log.error("Could not read saved logins from {}: {}", tokenStorePath, e.getMessage());
            return new HashMap<>();
        }
    }

    public synchronized void saveMalTokens(String accessToken, String refreshToken) throws IOException {
        Map<String, String> values = new HashMap<>();
        values.put("malAccessToken", accessToken);
        values.put("malRefreshToken", refreshToken);
        saveValues(values);
    }

    public synchronized String loadValue(String key) {
        return loadTokens().get(key);
    }

    public synchronized void saveValue(String key, String value) throws IOException {
        Map<String, String> values = new HashMap<>();
        values.put(key, value);
        saveValues(values);
    }

    /**
     * Saves several values in one write. A null value removes its key.
     */
    public synchronized void saveValues(Map<String, String> values) throws IOException {
        Map<String, String> state = readState();
        values.forEach((key, value) -> {
            if (value == null) {
                state.remove(key);
            } else {
                state.put(key, value);
            }
        });
        writeState(state);
    }

    private Map<String, String> readState() throws IOException {
        if (!Files.exists(tokenStorePath)) {
            return new HashMap<>();
        }
        Map<String, String> state = objectMapper.readValue(tokenStorePath.toFile(), TOKEN_MAP_TYPE);
        return state != null ? new HashMap<>(state) : new HashMap<>();
    }

    private void writeState(Map<String, String> state) throws IOException {
        Path parent = tokenStorePath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path temp = parent != null
                ? Files.createTempFile(parent, ".auth-tokens", ".tmp")
                : Files.createTempFile(".auth-tokens", ".tmp");
        try {
            try {
                // Temp files start as owner-only; keep the token file readable as before.
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-r--r--"));
            } catch (UnsupportedOperationException e) {
                // Not a POSIX file system (e.g. Windows); nothing to do.
            }
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), new HashMap<>(state));
            try {
                Files.move(temp, tokenStorePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, tokenStorePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
