package com.runterya.worldmap.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafeFilesTest {

    @Test
    void replacesExistingFile(@TempDir Path directory) throws IOException {
        Path target = directory.resolve("data.json");
        Files.writeString(target, "{\"old\":true}");

        SafeFiles.writeStringAtomically(target, "{\"new\":true}");

        assertEquals("{\"new\":true}", Files.readString(target));
    }

    @Test
    void leavesNoTemporaryFileBehind(@TempDir Path directory) throws IOException {
        Path target = directory.resolve("data.json");

        SafeFiles.writeStringAtomically(target, "content");

        try (Stream<Path> files = Files.list(directory)) {
            List<String> names = files.map(path -> path.getFileName().toString()).toList();
            assertEquals(List.of("data.json"), names);
        }
    }

    @Test
    void createsMissingParentDirectories(@TempDir Path directory) throws IOException {
        Path target = directory.resolve("nested").resolve("deeper").resolve("data.json");

        SafeFiles.writeStringAtomically(target, "content");

        assertTrue(Files.exists(target));
    }

    @Test
    void writesUtf8RegardlessOfPlatformCharset(@TempDir Path directory) throws IOException {
        Path target = directory.resolve("waypoints.json");

        SafeFiles.writeStringAtomically(target, "{\"name\":\"Üsküdar\"}");

        byte[] bytes = Files.readAllBytes(target);
        assertEquals("{\"name\":\"Üsküdar\"}", new String(bytes, StandardCharsets.UTF_8));
        assertFalse(new String(bytes, StandardCharsets.ISO_8859_1).contains("Üsküdar"));
    }
}
