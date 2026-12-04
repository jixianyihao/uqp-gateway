package io.trino.cli.bd;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/** Files and directories only their owner can read (0600 / 0700 on POSIX file systems). */
final class BdFiles
{
    private static final Set<PosixFilePermission> OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE = PosixFilePermissions.fromString("rw-------");

    private BdFiles() {}

    /** Creates the directory as 0700, or tightens an existing one to 0700. */
    static Path directory(Path directory)
            throws IOException
    {
        if (Files.isDirectory(directory)) {
            restrict(directory, OWNER_DIRECTORY);
        }
        else if (posix(directory)) {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY));
        }
        else {
            Files.createDirectories(directory);
        }
        return directory;
    }

    /** Creates the file as 0600 if it does not exist yet, otherwise tightens it to 0600. */
    static void ensureFile(Path file)
            throws IOException
    {
        try {
            if (posix(file)) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(OWNER_FILE));
            }
            else {
                Files.createFile(file);
            }
        }
        catch (FileAlreadyExistsException exists) {
            restrict(file, OWNER_FILE);
        }
    }

    /** Opens the file for writing from the start (UTF-8); a new file is created as 0600, an existing one keeps its mode. */
    static BufferedWriter newWriter(Path file)
            throws IOException
    {
        return newWriter(file, false);
    }

    static BufferedWriter newWriter(Path file, boolean append)
            throws IOException
    {
        Path absolute = file.toAbsolutePath();
        if (absolute.getParent() != null && !Files.isDirectory(absolute.getParent())) {
            throw new IOException("目录不存在：" + absolute.getParent());
        }
        if (!Files.exists(absolute)) {
            try {
                if (posix(absolute)) {
                    Files.createFile(absolute, PosixFilePermissions.asFileAttribute(OWNER_FILE));
                }
                else {
                    Files.createFile(absolute);
                }
            }
            catch (FileAlreadyExistsException raced) {
                // opened below
            }
        }
        return Files.newBufferedWriter(absolute, StandardCharsets.UTF_8, StandardOpenOption.WRITE,
                append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING);
    }

    /** Replaces the file atomically with a 0600 file holding the content. */
    static void writeString(Path file, String content)
            throws IOException
    {
        Path absolute = file.toAbsolutePath();
        // createTempFile makes the file 0600 on POSIX
        Path temp = Files.createTempFile(absolute.getParent(), ".bd-cli-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Best effort: deletes the directory's files (matching the glob) last modified before now - age. */
    static void deleteOlderThan(Path directory, String glob, Duration age)
    {
        Instant cutoff = Instant.now().minus(age);
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, glob)) {
            for (Path file : files) {
                if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                    Files.deleteIfExists(file);
                }
            }
        }
        catch (IOException | RuntimeException ignored) {
            // cleanup never fails a query
        }
    }

    private static void restrict(Path path, Set<PosixFilePermission> permissions)
    {
        if (!posix(path)) {
            return;
        }
        try {
            Files.setPosixFilePermissions(path, permissions);
        }
        catch (IOException | UnsupportedOperationException notOwner) {
            // best effort: someone else's file keeps its mode
        }
    }

    private static boolean posix(Path path)
    {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }
}
