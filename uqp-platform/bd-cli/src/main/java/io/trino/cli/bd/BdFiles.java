package io.trino.cli.bd;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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

    /** Creates the directory as 0700, or tightens an existing one to 0700; rejects symlinks. */
    static Path directory(Path directory)
            throws IOException
    {
        Path absolute = directory.toAbsolutePath();
        rejectSymlink(absolute);
        if (Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            restrict(absolute, OWNER_DIRECTORY);
        }
        else if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("路径不是目录：" + absolute);
        }
        else if (posix(absolute)) {
            Files.createDirectories(absolute, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY));
            restrict(absolute, OWNER_DIRECTORY);
        }
        else {
            Files.createDirectories(absolute);
        }
        return directory;
    }

    /** Creates the file as 0600 if it does not exist yet, otherwise tightens it to 0600; rejects symlinks. */
    static void ensureFile(Path file)
            throws IOException
    {
        Path absolute = file.toAbsolutePath();
        rejectSymlink(absolute);
        try {
            if (posix(absolute)) {
                Files.createFile(absolute, PosixFilePermissions.asFileAttribute(OWNER_FILE));
            }
            else {
                Files.createFile(absolute);
            }
        }
        catch (FileAlreadyExistsException exists) {
            rejectSymlink(absolute);
            restrict(absolute, OWNER_FILE);
        }
    }

    /** Opens the file for writing from the start (UTF-8), rejecting symlinks and enforcing 0600. */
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
        rejectSymlink(absolute);
        if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (posix(absolute)) {
                    Files.createFile(absolute, PosixFilePermissions.asFileAttribute(OWNER_FILE));
                }
                else {
                    Files.createFile(absolute);
                }
            }
            catch (FileAlreadyExistsException raced) {
                rejectSymlink(absolute);
            }
        }
        restrict(absolute, OWNER_FILE);
        return Files.newBufferedWriter(absolute, StandardCharsets.UTF_8, StandardOpenOption.WRITE,
                append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS);
    }

    /** Replaces the file atomically with a 0600 file holding the content; rejects symlinks. */
    static void writeString(Path file, String content)
            throws IOException
    {
        Path absolute = file.toAbsolutePath();
        rejectSymlink(absolute);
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

    /** Warns on stderr if a POSIX file (such as a config file with credentials) is accessible to group or others. */
    static void warnIfReadableByOthers(Path file)
    {
        if (file == null || !posix(file)) {
            return;
        }
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            if (permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                System.err.println("警告：配置文件 " + file.toAbsolutePath() + " 权限过于宽松（同组或其他用户可访问），建议执行 chmod 600 " + file.toAbsolutePath());
            }
        }
        catch (IOException | UnsupportedOperationException ignored) {
            // best effort warning on startup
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

    private static void rejectSymlink(Path path)
            throws IOException
    {
        if (Files.isSymbolicLink(path)) {
            throw new IOException("拒绝操作符号链接：" + path);
        }
    }

    private static void restrict(Path path, Set<PosixFilePermission> permissions)
            throws IOException
    {
        if (!posix(path)) {
            return;
        }
        rejectSymlink(path);
        try {
            Files.setPosixFilePermissions(path, permissions);
        }
        catch (UnsupportedOperationException ignored) {
            // Non-POSIX mount (e.g., WSL/Windows/shared FS)
        }
    }

    private static boolean posix(Path path)
    {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }
}
