package app.verirun.service;

import app.verirun.docker.DockerExecutor;
import app.verirun.docker.DockerExecutor.ContainerResult;
import app.verirun.dto.JobMessage;
import app.verirun.dto.VerilatorOptions;
import app.verirun.dto.VerilatorOptions.BuildMode;
import app.verirun.entity.SimulationJob;
import app.verirun.exception.InputMaterializationException;
import app.verirun.exception.SecurityPolicyViolationException;
import app.verirun.exception.UnsafeSimulationOutputException;
import app.verirun.repository.SimulationJobRepository;
import app.verirun.service.WorkerWorkspaceService.AttemptWorkspace;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.sonus21.rqueue.annotation.RqueueListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerService {

    private static final Logger log = LoggerFactory.getLogger(WorkerService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DockerExecutor dockerExecutor;
    private final SimulationJobRepository jobRepository;
    private final VerilatorCommandBuilder commandBuilder;
    private final VerilogParserService parserService;
    private final JobQueueService jobQueueService;
    private final WorkerWorkspaceService workspaceService;
    private final SimulationInputMaterializer inputMaterializer;
    private final VerilatorOptionsValidator optionsValidator;
    private final VerilogSanitizerService sanitizer;
    private final SimulationOutputPublisher outputPublisher;

    private final int buildTimeoutSeconds;
    private final int runTimeoutSeconds;
    private final long maxMemoryBytes;
    private final double cpuLimit;
    private final int maxLogSize;
    private final int jobTimeoutSeconds;
    private final int maxRetries;

    public WorkerService(DockerExecutor dockerExecutor, SimulationJobRepository jobRepository, VerilatorCommandBuilder commandBuilder, VerilogParserService parserService, JobQueueService jobQueueService,
                         WorkerWorkspaceService workspaceService, SimulationInputMaterializer inputMaterializer, VerilatorOptionsValidator optionsValidator, VerilogSanitizerService sanitizer, SimulationOutputPublisher outputPublisher, @Value("${app.worker.build-timeout-seconds:120}") int buildTimeoutSeconds, @Value("${app.worker.run-timeout-seconds:60}") int runTimeoutSeconds, @Value("${app.worker.max-memory-bytes:536870912}") long maxMemoryBytes,
                         @Value("${app.worker.cpu-limit:1}") double cpuLimit, @Value("${app.worker.max-log-size:100000}") int maxLogSize, @Value("${app.worker.job-timeout-seconds:180}") int jobTimeoutSeconds, @Value("${app.worker.max-retries:2}") int maxRetries) {

        this.dockerExecutor = dockerExecutor;
        this.jobRepository = jobRepository;
        this.commandBuilder = commandBuilder;
        this.parserService = parserService;
        this.jobQueueService = jobQueueService;
        this.workspaceService = workspaceService;
        this.inputMaterializer = inputMaterializer;
        this.optionsValidator = optionsValidator;
        this.sanitizer = sanitizer;
        this.outputPublisher = outputPublisher;
        this.buildTimeoutSeconds = buildTimeoutSeconds;
        this.runTimeoutSeconds = runTimeoutSeconds;
        this.maxMemoryBytes = maxMemoryBytes;
        this.cpuLimit = cpuLimit;
        this.maxLogSize = maxLogSize;
        this.jobTimeoutSeconds = jobTimeoutSeconds;
        this.maxRetries = maxRetries;
    }

    @RqueueListener(value = "${app.queue.job-name:verirun:job-queue}", numRetries = "${app.worker.max-retries:2}")
    public void processJob(JobMessage message) throws IOException, InterruptedException {
        String jobId = message.getJobId();
        Optional<SimulationJob> jobOpt = jobRepository.findByJobId(jobId);

        if (jobOpt.isEmpty()) {
            log.warn("Job {} not found in database", jobId);
            return;
        }

        SimulationJob job = jobOpt.get();

        if (job.getStatus() == SimulationJob.JobStatus.COMPLETED || job.getStatus() == SimulationJob.JobStatus.FAILED) {
            log.info("Job {} already in terminal state {}, skipping", jobId, job.getStatus());
            return;
        }

        Instant startedAt = Instant.now();
        int claimed = jobRepository.claimJob(jobId, startedAt);

        if (claimed == 0) {
            log.warn("Job {} was already claimed by another worker or is not in PENDING state", jobId);
            return;
        }

        log.info("Successfully claimed and processing job {}", jobId);

        job.setStatus(SimulationJob.JobStatus.RUNNING);
        job.setStartedAt(startedAt);

        AttemptWorkspace attemptWorkspace = null;

        try {
            optionsValidator.validate(job.getVerilatorOptions());
            attemptWorkspace = workspaceService.createAttemptWorkspace();

            UUID durableJobId = UUID.fromString(jobId);
            inputMaterializer.materialize(durableJobId, job.isTestbenchExpected(), attemptWorkspace.sandbox());
            sanitizer.sanitizeFile(attemptWorkspace.sandbox().resolve("design.sv"));
            if (job.isTestbenchExpected()) {
                sanitizer.sanitizeFile(attemptWorkspace.sandbox().resolve("testbench.sv"));
            }

            ContainerResult result = executeSimulation(job, attemptWorkspace.sandbox());
            String publishedLogs = outputPublisher.publish(durableJobId, attemptWorkspace, result.logs());

            job.setStatus(SimulationJob.JobStatus.COMPLETED);
            job.setResultJson(MAPPER.writeValueAsString(new ContainerResult(result.passed(), publishedLogs, result.exitCode(), result.needsSimulation())));
            job.setCompletedAt(Instant.now());
            jobRepository.save(job);

            log.info("Job {} completed and uploaded to storage", jobId);
        } catch (UnsafeSimulationOutputException | SecurityPolicyViolationException e) {
            log.warn("Job {} was rejected by the security policy", jobId, e);
            rejectJob(job, e);
        } catch (Exception e) {
            log.error("Job {} failed", jobId, e);
            handleJobFailure(job, e);
            throw e;
        } finally {
            cleanupAttemptWorkspace(attemptWorkspace, jobId);
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void recoverStuckJobs() {
        Instant cutoff = Instant.now().minusSeconds(jobTimeoutSeconds);
        List<SimulationJob> stuckJobs = jobRepository.findStuckJobs(cutoff);

        for (SimulationJob job : stuckJobs) {
            log.warn("Recovering stuck job {} (running since {})", job.getJobId(), job.getStartedAt());

            job.setStatus(SimulationJob.JobStatus.PENDING);
            job.setStartedAt(null);
            jobRepository.save(job);

            JobQueueService.PublicationResult publicationResult = jobQueueService.enqueueJob(job.getJobId());

            if (publicationResult == JobQueueService.PublicationResult.CONFIRMED) {
                log.info("Re-enqueued stuck job {}", job.getJobId());
            } else {
                log.warn("Queue publication was not confirmed for recovered stuck job {}", job.getJobId());
            }
        }
    }

    private void rejectJob(SimulationJob job, RuntimeException rejection) {
        job.setStatus(SimulationJob.JobStatus.FAILED);
        job.setErrorMessage(rejection.getMessage());
        job.setCompletedAt(Instant.now());
        jobRepository.save(job);
    }

    private void handleJobFailure(SimulationJob job, Exception e) {
        int retryCount = job.getRetryCount() != null ? job.getRetryCount() : 0;

        if (retryCount < maxRetries) {
            job.setRetryCount(retryCount + 1);
            job.setStatus(SimulationJob.JobStatus.PENDING);
            job.setStartedAt(null);
            job.setCompletedAt(null);

            log.warn("Job {} failed, retrying (attempt {}/{})", job.getJobId(), retryCount + 1, maxRetries);
        } else {
            job.setStatus(SimulationJob.JobStatus.FAILED);
            job.setErrorMessage(permanentErrorMessage(e));
            job.setCompletedAt(Instant.now());

            log.error("Job {} failed permanently after {} retries", job.getJobId(), maxRetries, e);
        }

        jobRepository.save(job);
    }

    private String permanentErrorMessage(Exception exception) {
        if (exception instanceof InputMaterializationException) {
            return exception.getMessage();
        }

        return "Worker execution failed";
    }

    private ContainerResult executeSimulation(SimulationJob job, Path sandbox) throws IOException, InterruptedException {

        VerilatorOptions options = job.getVerilatorOptions();
        boolean hasTestbench = job.isTestbenchExpected();

        Path targetFile = hasTestbench ? sandbox.resolve("testbench.sv") : sandbox.resolve("design.sv");

        String topModule = parserService.resolveTopModule(targetFile);
        boolean usesUvm = parserService.detectUvmUsage(targetFile);

        if (usesUvm && !hasTestbench) {
            throw new IllegalArgumentException("Testbench is required for UVM mode");
        }

        String[] buildCmd = commandBuilder.buildCommand(options, topModule, hasTestbench, usesUvm);

        boolean needsRun = options.buildMode() == BuildMode.BINARY && hasTestbench;

        log.info("Executing verilator build for job {}", job.getJobId());

        ContainerResult buildResult = dockerExecutor.runBuild(sandbox, buildCmd, !needsRun, maxMemoryBytes, cpuLimit, buildTimeoutSeconds, maxLogSize, job.getJobId());

        if (!buildResult.passed()) {
            return buildResult;
        }

        if (needsRun) {
            String[] simCmd = commandBuilder.simulationCommand(topModule, options.simArgs());

            return dockerExecutor.runSimulation(sandbox, simCmd, maxMemoryBytes, cpuLimit, runTimeoutSeconds, maxLogSize, buildResult.logs(), job.getJobId());
        }

        return buildResult;
    }

    private void cleanupAttemptWorkspace(AttemptWorkspace attemptWorkspace, String jobId) {

        if (attemptWorkspace == null) {
            return;
        }

        try {
            workspaceService.deleteAttemptWorkspace(attemptWorkspace);
            log.debug("Cleaned up worker workspace for job {}", jobId);
        } catch (Exception e) {
            log.warn("Failed to clean up worker workspace for job {}", jobId, e);
        }
    }
}