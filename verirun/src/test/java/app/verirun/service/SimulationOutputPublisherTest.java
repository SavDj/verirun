package app.verirun.service;

import app.verirun.exception.UnsafeSimulationOutputException;
import app.verirun.service.WorkerWorkspaceService.AttemptWorkspace;
import app.verirun.storage.SimulationStorageService;
import app.verirun.storage.SimulationStorageService.Output;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class SimulationOutputPublisherTest {

    private static final long MEBIBYTE = 1024 * 1024;

    @Mock
    private SimulationStorageService storageService;

    private SimulationOutputPublisher publisher;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        publisher = new SimulationOutputPublisher(new SandboxFileValidator(), storageService, MEBIBYTE, MEBIBYTE, 3);
    }

    @Test
    void publish_shouldStageAndUploadLogWaveformAndNestedModelWithSafeNames() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("success");
        Path logVictim = Files.writeString(tempDir.resolve("log-victim"), "keep log victim");
        Path modelVictim = Files.writeString(tempDir.resolve("model-victim"), "keep model victim");
        Files.createSymbolicLink(workspace.sandbox().resolve("simulation.log"), logVictim);
        Files.createSymbolicLink(workspace.sandbox().resolve("model.zip"), modelVictim);
        Files.writeString(workspace.sandbox().resolve("trace.vcd"), "waveform");
        Files.createDirectories(workspace.sandbox().resolve("obj_dir/nested"));
        Files.writeString(workspace.sandbox().resolve("obj_dir/nested/model.cpp"), "generated model");

        String logs = publisher.publish(jobId, workspace, "docker logs");

        Path stagedLog = workspace.publish().resolve("simulation.log");
        Path stagedWaveform = workspace.publish().resolve("waveform.vcd");
        Path stagedModel = workspace.publish().resolve("model.zip");
        verify(storageService).uploadOutput(jobId, Output.SIMULATION_LOG, stagedLog);
        verify(storageService).uploadOutput(jobId, Output.WAVEFORM, stagedWaveform);
        verify(storageService).uploadOutput(jobId, Output.MODEL, stagedModel);
        assertThat(logs).isEqualTo("docker logs");
        assertThat(Files.readString(stagedLog)).isEqualTo("docker logs");
        assertThat(Files.readString(stagedWaveform)).isEqualTo("waveform");
        try (ZipFile zip = new ZipFile(stagedModel.toFile())) {
            assertThat(zip.stream().map(ZipEntry::getName).toList()).containsExactly("nested/model.cpp");
            assertThat(zip.getInputStream(zip.getEntry("nested/model.cpp")).readAllBytes())
                    .isEqualTo("generated model".getBytes(StandardCharsets.UTF_8));
        }
        assertThat(Files.readString(logVictim)).isEqualTo("keep log victim");
        assertThat(Files.readString(modelVictim)).isEqualTo("keep model victim");
    }

    @Test
    void publish_shouldPublishOnlyLogWhenNoWaveformOrModelExists() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("log-only");

        publisher.publish(jobId, workspace, "compile failed");

        verify(storageService).uploadOutput(jobId, Output.SIMULATION_LOG, workspace.publish().resolve("simulation.log"));
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.WAVEFORM), any());
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.MODEL), any());
    }

    @Test
    void publish_shouldSkipWaveformWithNoteWhenMultipleWaveformsExist() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("multiple-vcd");
        Files.writeString(workspace.sandbox().resolve("first.vcd"), "first");
        Files.writeString(workspace.sandbox().resolve("second.VCD"), "second");

        String logs = publisher.publish(jobId, workspace, "logs");

        assertThat(logs).startsWith("logs").contains("Waveform not saved");
        assertThat(Files.readString(workspace.publish().resolve("simulation.log"))).isEqualTo(logs);
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.WAVEFORM), any());
    }

    @Test
    void publish_shouldSkipOversizedWaveformWithNote() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("large-vcd");
        sparseFile(workspace.sandbox().resolve("trace.vcd"), MEBIBYTE + 1);

        String logs = publisher.publish(jobId, workspace, "logs");

        assertThat(logs).startsWith("logs").contains("Waveform not saved");
        assertThat(Files.readString(workspace.publish().resolve("simulation.log"))).isEqualTo(logs);
        assertThat(workspace.publish().resolve("waveform.vcd")).doesNotExist();
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.WAVEFORM), any());
    }

    @Test
    void publish_shouldSkipModelWithNoteWhenFileCountExceedsLimit() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("many-model-files");
        Path objDir = Files.createDirectory(workspace.sandbox().resolve("obj_dir"));
        for (int index = 0; index < 4; index++) {
            Files.writeString(objDir.resolve("file" + index + ".cpp"), "content");
        }

        String logs = publisher.publish(jobId, workspace, "logs");

        assertThat(logs).startsWith("logs").contains("Model not saved");
        assertThat(Files.readString(workspace.publish().resolve("simulation.log"))).isEqualTo(logs);
        assertThat(workspace.publish().resolve("model.zip")).doesNotExist();
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.MODEL), any());
    }

    @Test
    void publish_shouldSkipModelWithNoteWhenTotalSizeExceedsLimit() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("large-model");
        Path objDir = Files.createDirectory(workspace.sandbox().resolve("obj_dir"));
        sparseFile(objDir.resolve("first.o"), MEBIBYTE / 2 + 1);
        sparseFile(objDir.resolve("second.o"), MEBIBYTE / 2 + 1);

        String logs = publisher.publish(jobId, workspace, "logs");

        assertThat(logs).startsWith("logs").contains("Model not saved");
        assertThat(Files.readString(workspace.publish().resolve("simulation.log"))).isEqualTo(logs);
        assertThat(workspace.publish().resolve("model.zip")).doesNotExist();
        verify(storageService, never()).uploadOutput(eq(jobId), eq(Output.MODEL), any());
    }

    @Test
    void publish_shouldRejectSymlinkWaveformWithoutUploading() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("unsafe-vcd");
        Path victim = Files.writeString(tempDir.resolve("waveform-victim"), "outside waveform");
        Files.createSymbolicLink(workspace.sandbox().resolve("trace.vcd"), victim);

        assertThatThrownBy(() -> publisher.publish(jobId, workspace, "logs"))
                .isInstanceOf(UnsafeSimulationOutputException.class)
                .hasMessage("Unsafe simulation output was rejected");

        verifyNoInteractions(storageService);
        assertThat(workspace.publish().resolve("waveform.vcd")).doesNotExist();
    }

    @Test
    void publish_shouldUploadNothingWhenNestedModelFileIsUnsafe() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("unsafe-model");
        Path victim = Files.writeString(tempDir.resolve("model-source-victim"), "outside model");
        Files.writeString(workspace.sandbox().resolve("trace.vcd"), "valid waveform");
        Files.createDirectories(workspace.sandbox().resolve("obj_dir/nested"));
        Files.createSymbolicLink(workspace.sandbox().resolve("obj_dir/nested/model.cpp"), victim);

        assertThatThrownBy(() -> publisher.publish(jobId, workspace, "logs"))
                .isInstanceOf(UnsafeSimulationOutputException.class);

        verifyNoInteractions(storageService);
        assertThat(workspace.publish().resolve("model.zip")).doesNotExist();
    }

    @Test
    void publish_shouldRejectModelFileNameContainingBackslash() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("backslash-model");
        Path objDir = Files.createDirectory(workspace.sandbox().resolve("obj_dir"));
        Files.writeString(objDir.resolve("..\\..\\escape.cpp"), "zip slip");

        assertThatThrownBy(() -> publisher.publish(jobId, workspace, "logs"))
                .isInstanceOf(UnsafeSimulationOutputException.class);

        verifyNoInteractions(storageService);
    }

    @Test
    void publish_shouldRejectSymlinkedModelDirectory() throws IOException {
        UUID jobId = UUID.randomUUID();
        AttemptWorkspace workspace = workspace("linked-obj-dir");
        Path outside = Files.createDirectory(tempDir.resolve("outside-model"));
        Files.writeString(outside.resolve("secret.cpp"), "outside model");
        Files.createSymbolicLink(workspace.sandbox().resolve("obj_dir"), outside);

        assertThatThrownBy(() -> publisher.publish(jobId, workspace, "logs"))
                .isInstanceOf(UnsafeSimulationOutputException.class);

        verifyNoInteractions(storageService);
    }

    private AttemptWorkspace workspace(String name) throws IOException {
        Path root = Files.createDirectory(tempDir.resolve(name));
        return new AttemptWorkspace(root, Files.createDirectory(root.resolve("sandbox")),
                Files.createDirectory(root.resolve("publish")));
    }

    private void sparseFile(Path path, long length) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.setLength(length);
        }
    }
}
