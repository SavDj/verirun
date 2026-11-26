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
    void deleteAttemptWorkspace_shouldDeleteDirectoriesLockedByTheJob() throws IOException {
        WorkerWorkspaceService service = new WorkerWorkspaceService(tempDir.resolve("workspace").toString());
        AttemptWorkspace attempt = service.createAttemptWorkspace();
        Path deeper = Files.createDirectories(attempt.sandbox().resolve("obj_dir/locked/deeper"));
        Files.writeString(deeper.resolve("model.cpp"), "generated model");

        Files.setPosixFilePermissions(deeper.getParent(), PosixFilePermissions.fromString("---------"));
        Files.setPosixFilePermissions(attempt.sandbox().resolve("obj_dir"), PosixFilePermissions.fromString("r-x------"));
        Files.setPosixFilePermissions(attempt.sandbox(), PosixFilePermissions.fromString("r-x------"));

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
    void deleteAttemptWorkspace_shouldStopAtMaximumDepth() throws IOException {
        WorkerWorkspaceService service = new WorkerWorkspaceService(tempDir.resolve("workspace").toString());
        AttemptWorkspace attempt = service.createAttemptWorkspace();
        Path deep = attempt.sandbox();
        for (int level = 0; level < 100; level++) {
            deep = deep.resolve("d");
        }
        Files.createDirectories(deep);

        assertThatThrownBy(() -> service.deleteAttemptWorkspace(attempt)).isInstanceOf(IOException.class);
    }

    @Test
    void constructor_shouldRejectRelativeConfiguredRoot() {
        assertThatThrownBy(() -> new WorkerWorkspaceService("relative/workspace"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
