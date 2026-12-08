package app.verirun.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

@Service
public class WorkerWorkspaceService {

    private static final int MAX_DEPTH = 8;
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    private final Path configuredRoot;

    public WorkerWorkspaceService(@Value("${app.workspace.base-path}") String workspaceBasePath) {
        Path configuredPath = Path.of(workspaceBasePath);
        if (!configuredPath.isAbsolute()) {
            throw new IllegalArgumentException("Worker workspace path must be absolute");
        }
        this.configuredRoot = configuredPath.normalize();
    }

    public AttemptWorkspace createAttemptWorkspace() throws IOException {
        try {
            Files.createDirectories(configuredRoot);
            Path realRoot = configuredRoot.toRealPath();
            Path attemptRoot = Files.createTempDirectory(realRoot, "attempt-").toRealPath();
            Path sandbox = Files.createDirectory(attemptRoot.resolve("sandbox"));
            Path publish = Files.createDirectory(attemptRoot.resolve("publish"));
            return new AttemptWorkspace(attemptRoot, sandbox, publish);
        } catch (IOException e) {
            throw new IOException("Failed to establish worker workspace", e);
        }
    }

    public void deleteAttemptWorkspace(AttemptWorkspace attemptWorkspace) throws IOException {
        if (attemptWorkspace == null || !Files.exists(attemptWorkspace.root())) {
            return;
        }

        try {
            Path realRoot = configuredRoot.toRealPath();
            Path realAttempt = attemptWorkspace.root().toRealPath();

            if (realAttempt.equals(realRoot) || !realAttempt.startsWith(realRoot)) {
                throw new IOException("Refusing to delete an invalid worker workspace");
            }

            boolean moved;
            do {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(realAttempt)) {
                    if (!(stream instanceof SecureDirectoryStream<Path> attempt)) {
                        throw new IOException("Secure directory streams are not supported");
                    }
                    moved = deleteContents(attempt, attempt, 1);
                }
            } while (moved);
            Files.delete(realAttempt);
        } catch (IOException e) {
            throw new IOException("Failed to clean up worker workspace", e);
        }
    }

    private static boolean deleteContents(SecureDirectoryStream<Path> attempt, SecureDirectoryStream<Path> directory, int depth) throws IOException {
        boolean moved = false;
        directory.getFileAttributeView(PosixFileAttributeView.class).setPermissions(OWNER_ONLY);
        for (Path entry : directory) {
            Path name = entry.getFileName();
            if (!directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes().isDirectory()) {
                directory.deleteFile(name);
            } else if (depth == MAX_DEPTH) {
                Files.setPosixFilePermissions(entry, OWNER_ONLY);
                directory.move(name, attempt, Path.of(UUID.randomUUID().toString()));
                moved = true;
            } else {
                try (SecureDirectoryStream<Path> child = openDirectory(directory, entry)) {
                    moved |= deleteContents(attempt, child, depth + 1);
                }
                directory.deleteDirectory(name);
            }
        }
        return moved;
    }

    private static SecureDirectoryStream<Path> openDirectory(SecureDirectoryStream<Path> parent, Path entry) throws IOException {
        try {
            return parent.newDirectoryStream(entry.getFileName(), LinkOption.NOFOLLOW_LINKS);
        } catch (AccessDeniedException e) {
            Files.setPosixFilePermissions(entry, OWNER_ONLY);
            return parent.newDirectoryStream(entry.getFileName(), LinkOption.NOFOLLOW_LINKS);
        }
    }

    public record AttemptWorkspace(Path root, Path sandbox, Path publish) {
    }
}
