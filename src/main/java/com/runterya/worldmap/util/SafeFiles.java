package com.runterya.worldmap.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** File helpers shared by the client and the server side of the mod. */
public final class SafeFiles {
    private SafeFiles() {
    }

    /**
     * Writes text to {@code target} without ever leaving a half-written file behind.
     *
     * <p>The content goes to a sibling {@code .tmp} file first, which is then moved over the
     * target. A crash or a full disk during the write therefore leaves the previous file
     * untouched instead of truncating it, and a reader never observes partial JSON.
     */
    public static void writeStringAtomically(Path target, String content) throws IOException {
        Path absolute = target.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                // Network shares and some Windows setups cannot move atomically. Replacing the
                // target is still safer than writing into it directly.
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // The failure that matters is the one being rethrown.
            }
            throw failure;
        }
    }
}
