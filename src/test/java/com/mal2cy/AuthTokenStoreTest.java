package com.mal2cy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mal2cy.service.AuthTokenStore;

class AuthTokenStoreTest {

    @TempDir
    Path dir;

    @Test
    void savesSeveralValuesAtOnceAndRemovesNullOnes() throws Exception {
        Path file = dir.resolve("auth-tokens.json");
        AuthTokenStore store = new AuthTokenStore(file.toString(), new ObjectMapper());
        store.saveValue("keep", "1");
        store.saveValue("drop", "2");

        Map<String, String> values = new HashMap<>();
        values.put("drop", null);
        values.put("new", "3");
        store.saveValues(values);

        assertEquals("1", store.loadValue("keep"));
        assertNull(store.loadValue("drop"));
        assertEquals("3", store.loadValue("new"));
        try (var files = Files.list(dir)) {
            assertEquals(1, files.count(), "no temporary files are left behind");
        }
    }

    @Test
    void neverOverwritesAFileItCannotRead() throws Exception {
        Path file = dir.resolve("auth-tokens.json");
        Files.writeString(file, "{\"crunchyrollTvRefreshToken\": \"precious\"");
        AuthTokenStore store = new AuthTokenStore(file.toString(), new ObjectMapper());

        assertThrows(IOException.class, () -> store.saveValue("other", "x"));
        assertEquals("{\"crunchyrollTvRefreshToken\": \"precious\"", Files.readString(file));
    }

    @Test
    void keepsTheTokenFileReadableOnPosixSystems() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path file = dir.resolve("auth-tokens.json");
        new AuthTokenStore(file.toString(), new ObjectMapper()).saveValue("k", "v");

        assertEquals("rw-r--r--", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(file)));
    }
}
