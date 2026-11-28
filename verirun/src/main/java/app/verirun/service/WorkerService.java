package app.verirun.service;

import app.verirun.docker.DockerExecutor;
import app.verirun.docker.DockerExecutor.ContainerResult;
import app.verirun.dto.JobMessage;
import app.verirun.dto.VerilatorOptions;
import app.verirun.dto.VerilatorOptions.BuildMode;
import app.verirun.entity.SimulationJob;
import app.verirun.exception.InputMaterializationException;
import app.verirun.exception.InvalidCodeException;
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
import java.util.Optional;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerService {

    private static final Logger log = LoggerFactory.getLogger(WorkerService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String WORKER_FAILURE = "Worker execution failed";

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

    @RqueueListener(value = "${app.queue.job-name:verirun:job-queue}", numRetries = "#{${app.worker.max-retries:2} + 1}")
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

        int attempt = job.getRetryCount();
        int claimed = jobRepository.claimJob(jobId, attempt, Instant.now());

        if (claimed == 0) {
            log.warn("Job {} was already claimed by another worker or is not in PENDING state", jobId);
            return;
        }

        log.info("Successfully claimed and processing job {}", jobId);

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
            outputPublisher.publish(durableJobId, attemptWorkspace, result.logs());

            String outcome = MAPPER.createObjectNode().put("passed", result.passed()).put("exitCode", result.exitCode()).put("needsSimulation", result.needsSimulation()).toString();
            jobRepository.completeAttempt(jobId, attempt, outcome, Instant.now());

            log.info("Job {} completed and uploaded to storage", jobId);
        } catch (UnsafeSimulationOutputException | SecurityPolicyViolationException | InvalidCodeException e) {
            log.warn("Job {} was rejected", jobId, e);
            jobRepository.failAttempt(jobId, attempt, e.getMessage(), Instant.now());
        } catch (Exception e) {
            if (attempt < maxRetries) {
                log.warn("Job {} failed, retrying (attempt {}/{})", jobId, attempt + 1, maxRetries, e);
                jobRepository.retryAttempt(jobId, attempt, Instant.now());
                throw e;
            }
            log.error("Job {} failed permanently after {} retries", jobId, maxRetries, e);
            jobRepository.failAttempt(jobId, attempt, permanentErrorMessage(e), Instant.now());
        } finally {
            cleanupAttemptWorkspace(attemptWorkspace, jobId);
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void recoverStuckJobs() {
        Instant now = Instant.now();

        for (SimulationJob job : jobRepository.findStuckJobs(now.minusSeconds(jobTimeoutSeconds))) {
            int attempt = job.getRetryCount();

            if (attempt >= maxRetries) {
                log.warn("Failing stuck job {} (running since {})", job.getJobId(), job.getStartedAt());
                jobRepository.failAttempt(job.getJobId(), attempt, WORKER_FAILURE, now);
            } else if (jobRepository.retryAttempt(job.getJobId(), attempt, now) == 1) {
                log.warn("Recovering stuck job {} (running since {})", job.getJobId(), job.getStartedAt());
                jobQueueService.enqueueJob(job.getJobId());
            }
        }
    }

    @Scheduled(fixedDelay = 30000)
    public void requeueAbandonedJobs() {
        Instant now = Instant.now();
        Instant cutoff = now.minusSeconds(jobTimeoutSeconds);

        for (String jobId : jobRepository.findAbandonedPendingJobIds(cutoff)) {
            if (jobRepository.requeuePendingJob(jobId, cutoff, now) == 1) {
                log.warn("Re-enqueuing job {} that has waited in the queue since before {}", jobId, cutoff);
                jobQueueService.enqueueJob(jobId);
            }
        }
    }

    private String permanentErrorMessage(Exception exception) {
        if (exception instanceof InputMaterializationException) {
            return exception.getMessage();
        }

        return WORKER_FAILURE;
    }

    private ContainerResult executeSimulation(SimulationJob job, Path sandbox) throws IOException, InterruptedException {

        VerilatorOptions options = job.getVerilatorOptions();
        boolean hasTestbench = job.isTestbenchExpected();

        Path targetFile = hasTestbench ? sandbox.resolve("testbench.sv") : sandbox.resolve("design.sv");

        String topModule = parserService.resolveTopModule(targetFile);
        boolean usesUvm = parserService.detectUvmUsage(targetFile);

        if (usesUvm && !hasTestbench) {
            throw new InvalidCodeException("Testbench is required for UVM mode");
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