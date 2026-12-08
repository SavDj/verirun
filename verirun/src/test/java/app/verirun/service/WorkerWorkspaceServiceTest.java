package app.verirun.service;

import app.verirun.service.WorkerWorkspaceService.AttemptWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerWorkspaceServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void createAttemptWorkspace_shouldCreateDistinctAttemptsWithSandboxAndPublishUnderConfiguredRoot() throws IOException {
        Path root = tempDir.resolve("workspace");
        WorkerWorkspaceService service = new WorkerWorkspaceService(root.toString());

        AttemptWorkspace first = service.createAttemptWorkspace();
        AttemptWorkspace second = service.createAttemptWorkspace();

        assertThat(first.root()).isDirectory().startsWith(root.toRealPath());
        assertThat(first.sandbox()).isDirectory().isEqualTo(first.root().resolve("sandbox"));
        assertThat(first.publish()).isDirectory().isEqualTo(first.root().resolve("publish"));
        assertThat(second.root()).isNotEqualTo(first.root());
    }

    @Test
    void deleteAttemptWorkspace_shouldDeleteAttemptRecursivelyWithoutDeletingRoot() throws IOException {
        Path root = tempDir.resolve("workspace");
        WorkerWorkspaceService service = new WorkerWorkspaceService(root.toString());

        AttemptWorkspace attempt = service.createAttemptWorkspace();
        Path rootSentinel = Files.writeString(root.resolve("keep.txt"), "keep");

        Path nestedFile = attempt.sandbox().resolve("obj_dir/nested/model.cpp");
        Files.createDirectories(nestedFile.getParent());
        Files.writeString(nestedFile, "generated model");

        service.deleteAttemptWorkspace(attempt);

        assertThat(attempt.root()).doesNotExist();
        assertThat(rootSentinel).exists();
    }

    @Test
    void deleteAttemptWorkspace_shouldDeleteInsideReadOnlyDirectories() throws IOException {
        WorkerWorkspaceService service = new WorkerWorkspaceService(tempDir.resolve("workspace").toString());
        AttemptWorkspace attempt = service.createAttemptWorkspace();
        Path objDir = Files.createDirectory(attempt.sandbox().resolve("obj_dir"));
        Files.writeString(objDir.resolve("model.cpp"), "generated model");
        Files.setPosixFilePermissions(objDir, PosixFilePermissions.fromString("r-x------"));

        service.deleteAttemptWorkspace(attempt);

        assertThat(attempt.root()).doesNotExist();
    }

    @Test
    void deleteAttemptWorkspace_shouldRemoveLinksWithoutTouchingTheirTargets() throws IOException {
        WorkerWorkspaceService service = new WorkerWorkspaceService(tempDir.resolve("workspace").toString());
        AttemptWorkspace attempt = service.createAttemptWorkspace();
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Path outsideFile = Files.writeString(outside.resolve("keep.txt"), "keep");
        Set<PosixFilePermission> outsidePermissions = Files.getPosixFilePermissions(outside);
        Files.createSymbolicLink(attempt.sandbox().resolve("linked-directory"), outside);
        Files.createSymbolicLink(attempt.sandbox().resolve("linked-file"), outsideFile);

        service.deleteAttemptWorkspace(attempt);

        assertThat(attempt.root()).doesNotExist();
        assertThat(outsideFile).hasContent("keep");
        assertThat(Files.getPosixFilePermissions(outside)).isEqualTo(outsidePermissions);
    }

    @Test
    void deleteAttemptWorkspace_shouldDeleteLockedTreeTooDeepForAbsolutePaths() throws IOException {
        WorkerWorkspaceService service = new WorkerWorkspaceService(tempDir.resolve("workspace").toString());
        AttemptWorkspace attempt = service.createAttemptWorkspace();
        String name = "d".repeat(255);
        Path chain = Files.createDirectory(attempt.sandbox().resolve("chain"));
        for (int level = 0; level < 200; level++) {
            Path next = Files.createDirectory(attempt.sandbox().resolve("next"));
            Files.move(chain, next.resolve(name));
            Files.move(next, chain);
            Files.setPosixFilePermissions(chain.resolve(name), PosixFilePermissions.fromString("---------"));
        }

        service.deleteAttemptWorkspace(attempt);

        assertThat(attempt.root()).doesNotExist();
    }

    @Test
    void constructor_shouldRejectRelativeConfiguredRoot() {
        assertThatThrownBy(() -> new WorkerWorkspaceService("relative/workspace"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
