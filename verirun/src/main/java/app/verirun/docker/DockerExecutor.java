package app.verirun.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.async.ResultCallbackTemplate;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Component
@Profile("worker")
public class DockerExecutor {

    private static final Logger log = LoggerFactory.getLogger(DockerExecutor.class);

    private final DockerClient dockerClient;
    private final String verilatorImage;

    public DockerExecutor(DockerClient dockerClient,
                          @Value("${app.docker.verilator-image:verirun/verilator-uvm:latest}") String verilatorImage) throws IOException {
        Path probe = Files.createTempFile("verirun-worker-", null);
        try {
            nonRootOwner(probe);
        } finally {
            Files.delete(probe);
        }
        this.dockerClient = dockerClient;
        this.verilatorImage = verilatorImage;
    }

    public ContainerResult runBuild(Path sandbox, String[] buildCmd,
                                    boolean generateModelOnly, long maxMemoryBytes, double cpuLimit,
                                    int buildTimeoutSeconds, int maxLogSize, String jobId) throws InterruptedException {

        HostConfig hostConfig = createHostConfig(sandbox, maxMemoryBytes, cpuLimit, false);
        ContainerResult result = executeContainer(buildCmd, nonRootOwner(sandbox), hostConfig, buildTimeoutSeconds, maxLogSize, jobId, "build");

        if (!result.passed() || generateModelOnly) {
            return result;
        }

        return new ContainerResult(true, result.logs(), 0, true);
    }

    public ContainerResult runSimulation(Path sandbox, String[] simCmd,
                                         long maxMemoryBytes, double cpuLimit,
                                         int runTimeoutSeconds, int maxLogSize,
                                         String buildLogs, String jobId) throws InterruptedException {

        HostConfig hostConfig = createHostConfig(sandbox, maxMemoryBytes, cpuLimit, true);
        ContainerResult result = executeContainer(simCmd, nonRootOwner(sandbox), hostConfig, runTimeoutSeconds, maxLogSize, jobId, "simulation");

        return new ContainerResult(
                result.passed(),
                buildLogs + "\n=== SIMULATION OUTPUT ===\n" + result.logs(),
                result.exitCode()
        );
    }

    private HostConfig createHostConfig(Path sandbox, long maxMemoryBytes, double cpuLimit, boolean readOnlyRootfs) {
        return HostConfig.newHostConfig()
                .withBinds(Bind.parse(sandbox.toAbsolutePath() + ":/workspace"))
                .withMemory(maxMemoryBytes)
                .withNanoCPUs(toNanoCpus(cpuLimit))
                .withNetworkMode("none")
                .withPidsLimit(64L)
                .withReadonlyRootfs(readOnlyRootfs)
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges"));
    }

    private static String nonRootOwner(Path path) {
        try {
            Map<String, Object> owner = Files.readAttributes(path, "unix:uid,gid", LinkOption.NOFOLLOW_LINKS);
            int uid = (Integer) owner.get("uid");
            int gid = (Integer) owner.get("gid");
            if (uid <= 0 || gid <= 0) {
                throw new IllegalStateException("Simulation containers must not run as root");
            }
            return uid + ":" + gid;
        } catch (IOException | UnsupportedOperationException e) {
            throw new IllegalStateException("File owner could not be determined", e);
        }
    }

    private static long toNanoCpus(double cpuLimit) {
        if (!Double.isFinite(cpuLimit) || cpuLimit <= 0) {
            throw new IllegalArgumentException(
                    "CPU limit must be a positive finite number"
            );
        }

        return Math.round(cpuLimit * 1_000_000_000L);
    }

    private ContainerResult executeContainer(String[] cmd, String user, HostConfig hostConfig,
                                             int timeoutSeconds, int maxLogSize, String jobId, String phase) throws InterruptedException {
        CreateContainerResponse container = dockerClient.createContainerCmd(verilatorImage)
                .withCmd(cmd)
                .withUser(user)
                .withHostConfig(hostConfig)
                .withLabels(Map.of("app", "verirun", "jobId", jobId, "phase", phase))
                .withWorkingDir("/workspace")
                .exec();

        String containerId = container.getId();
        try {
            String[] warnings = container.getWarnings();
            if (warnings != null && warnings.length > 0) {
                throw new IllegalStateException("Docker did not apply all container settings: " + String.join(" ", warnings));
            }

            dockerClient.startContainerCmd(containerId).exec();

            WaitContainerResultCallback waitCallback = new WaitContainerResultCallback();
            dockerClient.waitContainerCmd(containerId).exec(waitCallback);

            boolean completed = waitCallback.awaitCompletion(timeoutSeconds, TimeUnit.SECONDS);

            if (!completed) {
                return new ContainerResult(false, "Execution timed out after " + timeoutSeconds + " seconds", -1);
            }

            Long exitCode = dockerClient.inspectContainerCmd(containerId).exec().getState().getExitCodeLong();
            String logs = fetchLogs(containerId, maxLogSize);

            boolean passed = exitCode != null && (exitCode == 0 || (phase.equals("simulation") && exitCode == 127));
            return new ContainerResult(passed, logs, exitCode != null ? exitCode.intValue() : -1);
        } finally {
            removeContainer(containerId, phase);
        }
    }

    private String fetchLogs(String containerId, int maxLogSize) throws InterruptedException {
        LogToStringCallback logCallback = new LogToStringCallback(maxLogSize);
        dockerClient.logContainerCmd(containerId)
                .withStdOut(true)
                .withStdErr(true)
                .withFollowStream(true)
                .withSince(0)
                .exec(logCallback)
                .awaitCompletion(5, TimeUnit.SECONDS);
        return logCallback.toString();
    }

    private void removeContainer(String containerId, String phase) {
        try {
            dockerClient.removeContainerCmd(containerId).withForce(true).exec();
            log.debug("Removed {} container {}", phase, containerId);
        } catch (NotFoundException e) {
            log.debug("{} container {} already removed", phase, containerId);
        }
    }

    public record ContainerResult(boolean passed, String logs, int exitCode, boolean needsSimulation) {
        public ContainerResult(boolean passed, String logs, int exitCode) {
            this(passed, logs, exitCode, false);
        }
    }

    private static class LogToStringCallback extends ResultCallbackTemplate<LogToStringCallback, Frame> {
        private final StringBuilder output = new StringBuilder();
        private final int maxLogSize;
        private boolean truncated = false;

        public LogToStringCallback(int maxLogSize) {
            this.maxLogSize = maxLogSize;
        }

        @Override
        public void onNext(Frame item) {
            if (truncated) return;

            String payload = new String(item.getPayload());
            if (output.length() + payload.length() > maxLogSize) {
                output.append(payload, 0, maxLogSize - output.length());
                truncated = true;
            } else {
                output.append(payload);
            }
        }

        @Override
        public String toString() {
            if (truncated) {
                return output.toString() + "\n[TRUNCATED - log size limit exceeded]";
            }
            return output.toString();
        }
    }
}