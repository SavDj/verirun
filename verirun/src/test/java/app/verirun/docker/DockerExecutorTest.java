package app.verirun.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.KillContainerCmd;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Ulimit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DockerExecutorTest {

    @Mock
    private DockerClient dockerClient;

    @Mock(answer = Answers.RETURNS_SELF)
    private CreateContainerCmd createCommand;

    @Mock
    private CreateContainerResponse createResponse;

    @Mock
    private StartContainerCmd startCommand;

    @Mock
    private WaitContainerCmd waitCommand;

    @Mock
    private InspectContainerCmd inspectCommand;

    @Mock
    private InspectContainerResponse inspectResponse;

    @Mock
    private InspectContainerResponse.ContainerState containerState;

    @Mock(answer = Answers.RETURNS_SELF)
    private LogContainerCmd logCommand;

    @Mock
    private Closeable logStream;

    @Mock
    private KillContainerCmd killCommand;

    @Mock(answer = Answers.RETURNS_SELF)
    private RemoveContainerCmd removeCommand;

    private DockerExecutor executor;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        executor = new DockerExecutor(dockerClient, "verilator:test", 4096L);
    }

    @Test
    void runPhases_shouldBindOnlySandboxWithIsolationAndRemoveContainers() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(0L);
        prepareLogs("container logs".getBytes());

        DockerExecutor.ContainerResult build = executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.5, 1, 1000, "job-1");
        DockerExecutor.ContainerResult simulation = executor.runSimulation(sandbox, new String[]{"./obj_dir/Vtb"}, 512L, 1.5, 1, 1000, "build logs", "job-1");

        verify(createCommand, times(2)).withUser(Files.getAttribute(sandbox, "unix:uid") + ":" + Files.getAttribute(sandbox, "unix:gid"));
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCommand, times(2)).withHostConfig(hostConfigCaptor.capture());
        for (HostConfig hostConfig : hostConfigCaptor.getAllValues()) {
            assertThat(hostConfig.getBinds()).hasSize(1);
            assertThat(hostConfig.getBinds()[0].getPath()).isEqualTo(sandbox.toAbsolutePath().toString());
            assertThat(hostConfig.getBinds()[0].getVolume().getPath()).isEqualTo("/workspace");
            assertThat(hostConfig.getBinds()[0].getAccessMode()).isEqualTo(AccessMode.rw);
            assertThat(hostConfig.getNetworkMode()).isEqualTo("none");
            assertThat(hostConfig.getCapDrop()).containsExactly(Capability.ALL);
            assertThat(hostConfig.getSecurityOpts()).containsExactly("no-new-privileges");
            assertThat(hostConfig.getPidsLimit()).isEqualTo(64L);
            assertThat(hostConfig.getMemory()).isEqualTo(512L);
            assertThat(hostConfig.getNanoCPUs()).isEqualTo(1_500_000_000L);
            assertThat(hostConfig.getUlimits()).containsExactly(new Ulimit("fsize", 4096L, 4096L));
            assertThat(hostConfig.getLogConfig()).isEqualTo(new LogConfig(LogConfig.LoggingType.JSON_FILE, Map.of("max-size", "10m", "max-file", "2")));
            assertThat(hostConfig.getInit()).isTrue();
        }
        assertThat(build).isEqualTo(new DockerExecutor.ContainerResult(true, "container logs", 0));
        assertThat(simulation).isEqualTo(new DockerExecutor.ContainerResult(true, "build logs\n=== SIMULATION OUTPUT ===\ncontainer logs", 0));
        verify(removeCommand, times(2)).withForce(true);
        verify(removeCommand, times(2)).exec();
    }

    @Test
    void runBuild_shouldRefuseRootOwnedSandboxBeforeCreatingContainer() {
        Path rootOwnedDirectory = Path.of("/");

        assertThatThrownBy(() -> executor.runBuild(rootOwnedDirectory, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1"))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(dockerClient);
    }

    @Test
    void runBuild_shouldRemoveContainerWithoutStartingItWhenDockerDropsALimit() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("dropped-limit-sandbox"));
        when(dockerClient.createContainerCmd("verilator:test")).thenReturn(createCommand);
        when(createCommand.exec()).thenReturn(createResponse);
        when(createResponse.getId()).thenReturn("container-1");
        when(createResponse.getWarnings()).thenReturn(new String[]{"Your kernel does not support memory limit capabilities or the cgroup is not mounted. Limitation discarded."});
        when(dockerClient.removeContainerCmd("container-1")).thenReturn(removeCommand);

        assertThatThrownBy(() -> executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Limitation discarded");

        verify(dockerClient, never()).startContainerCmd(any());
        verify(removeCommand).withForce(true);
        verify(removeCommand).exec();
    }

    @Test
    void runBuild_shouldStopContainerAndKeepPartialLogsWhenTimeLimitIsReached() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("timeout-sandbox"));
        prepareCreatedContainer();
        when(dockerClient.waitContainerCmd("container-1")).thenReturn(waitCommand);
        when(waitCommand.exec(any())).thenAnswer(invocation -> invocation.getArgument(0));
        AtomicReference<ResultCallback<Frame>> followedLogs = new AtomicReference<>();
        when(dockerClient.logContainerCmd("container-1")).thenReturn(logCommand);
        when(logCommand.exec(any())).thenAnswer(invocation -> {
            followedLogs.set(invocation.getArgument(0));
            followedLogs.get().onNext(new Frame(StreamType.STDOUT, "partial output".getBytes()));
            return followedLogs.get();
        });
        when(dockerClient.killContainerCmd("container-1")).thenReturn(killCommand);
        when(killCommand.exec()).thenAnswer(invocation -> {
            followedLogs.get().onComplete();
            return null;
        });

        DockerExecutor.ContainerResult result = executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 0, 1000, "job-1");

        assertThat(result.passed()).isFalse();
        assertThat(result.logs()).startsWith("partial output\n").contains("time limit");
        verify(removeCommand).exec();
    }

    @Test
    void runBuild_shouldNoteMemoryLimitWhenContainerWasOomKilled() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("oom-sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(2L);
        when(containerState.getOOMKilled()).thenReturn(true);
        prepareLogs("cc1plus killed".getBytes());

        DockerExecutor.ContainerResult result = executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L * 1024 * 1024, 1.0, 1, 1000, "job-1");

        assertThat(result.passed()).isFalse();
        assertThat(result.logs()).startsWith("cc1plus killed\n").contains("512 MiB");
    }

    @Test
    void runSimulation_shouldNoteSignalWhenExitCodeIsAbove128() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("signal-sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(134L);
        prepareLogs();

        DockerExecutor.ContainerResult result = executor.runSimulation(sandbox, new String[]{"./obj_dir/Vtb"}, 512L, 1.0, 1, 1000, "build logs", "job-1");

        assertThat(result.logs()).contains("signal 6");
    }

    @Test
    void runBuild_shouldDecodeCharacterSplitAcrossLogFrames() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("split-sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(0L);
        prepareLogs(new byte[]{'a', (byte) 0xC3}, new byte[]{(byte) 0xA9, 'b'});

        DockerExecutor.ContainerResult result = executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1");

        assertThat(result.logs()).isEqualTo("aéb");
    }

    @Test
    void runBuild_shouldStopReadingLogsAtSizeLimit() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("log-limit-sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(0L);
        when(dockerClient.logContainerCmd("container-1")).thenReturn(logCommand);
        when(logCommand.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onStart(logStream);
            callback.onNext(new Frame(StreamType.STDOUT, "abcdef".getBytes()));
            return callback;
        });

        DockerExecutor.ContainerResult result = executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 4, "job-1");

        assertThat(result.logs()).startsWith("abcd\n").contains("TRUNCATED");
        verify(logStream).close();
    }

    @Test
    void runBuild_shouldThrowWhenLogsDoNotFinishAfterContainerStops() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("unfinished-logs-sandbox"));
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(0L);
        when(dockerClient.logContainerCmd("container-1")).thenReturn(logCommand);
        when(logCommand.exec(any())).thenAnswer(invocation -> invocation.getArgument(0));

        assertThatThrownBy(() -> executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("logs");
    }

    @Test
    void runBuild_shouldThrowInsteadOfReturningResultWhenRemovalFails() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("unremovable-sandbox"));
        RuntimeException removalFailure = new IllegalStateException("could not kill running container");
        prepareCreatedContainer();
        prepareCompletedWait();
        prepareExit(0L);
        prepareLogs("container logs".getBytes());
        when(removeCommand.exec()).thenThrow(removalFailure);

        assertThatThrownBy(() -> executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1"))
                .isSameAs(removalFailure);
    }

    @Test
    void runBuild_shouldRemoveNeverStartedContainerAndPropagateStartFailure() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("start-failure-sandbox"));
        RuntimeException startFailure = new IllegalStateException("Docker API unavailable");
        prepareCreatedContainer();
        when(startCommand.exec()).thenThrow(startFailure);

        assertThatThrownBy(() -> executor.runBuild(sandbox, new String[]{"verilator"}, true, 512L, 1.0, 1, 1000, "job-1"))
                .isSameAs(startFailure);

        verify(removeCommand).withForce(true);
        verify(removeCommand).exec();
    }

    private void prepareCreatedContainer() {
        when(dockerClient.createContainerCmd("verilator:test")).thenReturn(createCommand);
        when(createCommand.exec()).thenReturn(createResponse);
        when(createResponse.getId()).thenReturn("container-1");
        when(dockerClient.startContainerCmd("container-1")).thenReturn(startCommand);
        when(dockerClient.removeContainerCmd("container-1")).thenReturn(removeCommand);
    }

    private void prepareCompletedWait() {
        when(dockerClient.waitContainerCmd("container-1")).thenReturn(waitCommand);
        when(waitCommand.exec(any())).thenAnswer(invocation -> complete(invocation.getArgument(0)));
    }

    private void prepareExit(long exitCode) {
        when(dockerClient.inspectContainerCmd("container-1")).thenReturn(inspectCommand);
        when(inspectCommand.exec()).thenReturn(inspectResponse);
        when(inspectResponse.getState()).thenReturn(containerState);
        when(containerState.getExitCodeLong()).thenReturn(exitCode);
    }

    private void prepareLogs(byte[]... payloads) {
        when(dockerClient.logContainerCmd("container-1")).thenReturn(logCommand);
        when(logCommand.exec(any())).thenAnswer(invocation -> {
            ResultCallback<Frame> callback = invocation.getArgument(0);
            for (byte[] payload : payloads) {
                callback.onNext(new Frame(StreamType.STDOUT, payload));
            }
            callback.onComplete();
            return callback;
        });
    }

    private <T> ResultCallback<T> complete(ResultCallback<T> callback) {
        callback.onComplete();
        return callback;
    }
}
