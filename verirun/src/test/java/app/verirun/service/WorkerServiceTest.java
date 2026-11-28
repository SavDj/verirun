package app.verirun.service;

import app.verirun.docker.DockerExecutor;
import app.verirun.docker.DockerExecutor.ContainerResult;
import app.verirun.dto.JobMessage;
import app.verirun.dto.VerilatorOptions;
import app.verirun.dto.VerilatorOptions.BuildMode;
import app.verirun.dto.VerilatorOptions.OptimizationLevel;
import app.verirun.entity.SimulationJob;
import app.verirun.entity.User;
import app.verirun.exception.InputMaterializationException;
import app.verirun.exception.SecurityPolicyViolationException;
import app.verirun.exception.UnsafeSimulationOutputException;
import app.verirun.repository.SimulationJobRepository;
import app.verirun.service.WorkerWorkspaceService.AttemptWorkspace;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.sonus21.rqueue.annotation.RqueueListener;
import com.github.sonus21.rqueue.utils.ValueResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkerServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Mock
    private SimulationJobRepository jobRepository;

    @Mock
    private DockerExecutor dockerExecutor;

    @Mock
    private VerilatorCommandBuilder commandBuilder;

    @Mock
    private VerilogParserService parserService;

    @Mock
    private JobQueueService jobQueueService;

    @Mock
    private WorkerWorkspaceService workspaceService;

    @Mock
    private SimulationInputMaterializer inputMaterializer;

    @Mock
    private VerilatorOptionsValidator optionsValidator;

    @Mock
    private VerilogSanitizerService sanitizer;

    @Mock
    private SimulationOutputPublisher outputPublisher;

    private WorkerService workerService;
    private User owner;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        owner = new User("worker-owner@verirun.com");
        owner.setId(UUID.randomUUID());
        workerService = new WorkerService(
                dockerExecutor,
                jobRepository,
                commandBuilder,
                parserService,
                jobQueueService,
                workspaceService,
                inputMaterializer,
                optionsValidator,
                sanitizer,
                outputPublisher,
                120,
                60,
                536870912L,
                1.0,
                100000,
                180,
                2
        );
    }

    @Test
    void processJob_shouldLetQueueDeliverTheFirstAttemptAndEveryRetry() throws Exception {
        String numRetries = WorkerService.class.getMethod("processJob", JobMessage.class).getAnnotation(RqueueListener.class).numRetries();

        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("worker", Map.of("app.worker.max-retries", "5")));
            context.refresh();

            assertThat(ValueResolver.resolveKeyToInteger(context, numRetries)).isEqualTo(6);
        }
    }

    @Test
    void recoverStuckJobs_shouldRetryAndRepublishJobRunningPastTheTimeout() {
        SimulationJob stuckJob = stuckJob(1);
        when(jobRepository.findStuckJobs(any(Instant.class))).thenReturn(List.of(stuckJob));
        when(jobRepository.retryAttempt(eq(stuckJob.getJobId()), eq(1), any(Instant.class))).thenReturn(1);
        Instant before = Instant.now();

        workerService.recoverStuckJobs();

        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(jobRepository).findStuckJobs(cutoffCaptor.capture());
        assertThat(cutoffCaptor.getValue()).isBetween(before.minusSeconds(180), Instant.now().minusSeconds(180));
        verify(jobQueueService).enqueueJob(stuckJob.getJobId());
    }

    @Test
    void recoverStuckJobs_shouldNotPublishWhenAnotherNodeRecoveredTheJobFirst() {
        SimulationJob stuckJob = stuckJob(1);
        when(jobRepository.findStuckJobs(any(Instant.class))).thenReturn(List.of(stuckJob));
        when(jobRepository.retryAttempt(eq(stuckJob.getJobId()), eq(1), any(Instant.class))).thenReturn(0);

        workerService.recoverStuckJobs();

        verifyNoInteractions(jobQueueService);
    }

    @Test
    void recoverStuckJobs_shouldFailStuckJobWithoutRetriesLeft() {
        SimulationJob stuckJob = stuckJob(2);
        when(jobRepository.findStuckJobs(any(Instant.class))).thenReturn(List.of(stuckJob));

        workerService.recoverStuckJobs();

        verify(jobRepository).failAttempt(eq(stuckJob.getJobId()), eq(2), anyString(), any(Instant.class));
        verifyNoInteractions(jobQueueService);
    }

    @Test
    void requeueAbandonedJobs_shouldPublishOnlyJobsThisNodeRequeuedAfterTheTimeout() {
        when(jobRepository.findAbandonedPendingJobIds(any(Instant.class))).thenReturn(List.of("requeued", "taken"));
        when(jobRepository.requeuePendingJob(eq("requeued"), any(Instant.class), any(Instant.class))).thenReturn(1);
        when(jobRepository.requeuePendingJob(eq("taken"), any(Instant.class), any(Instant.class))).thenReturn(0);
        Instant before = Instant.now();

        workerService.requeueAbandonedJobs();

        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);
        verify(jobRepository).findAbandonedPendingJobIds(cutoffCaptor.capture());
        assertThat(cutoffCaptor.getValue()).isBetween(before.minusSeconds(180), Instant.now().minusSeconds(180));
        verify(jobRepository).requeuePendingJob(eq("requeued"), eq(cutoffCaptor.getValue()), any(Instant.class));
        verify(jobQueueService).enqueueJob("requeued");
        verify(jobQueueService, never()).enqueueJob("taken");
    }

    @Test
    void processJob_shouldStopWhenJobDoesNotExist() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.empty());

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).findByJobId(jobId.toString());
        verifyNoMoreInteractions(jobRepository);
        verifyNoInteractions(workspaceService, inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher, jobQueueService);
    }

    @ParameterizedTest
    @EnumSource(value = SimulationJob.JobStatus.class, names = {"COMPLETED", "FAILED"})
    void processJob_shouldSkipWhenJobIsTerminal(SimulationJob.JobStatus status) throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        job.setStatus(status);
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.of(job));

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).findByJobId(jobId.toString());
        verifyNoMoreInteractions(jobRepository);
        verifyNoInteractions(workspaceService, inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher, jobQueueService);
    }

    @Test
    void processJob_shouldStopWhenClaimIsRejected() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.of(job));
        when(jobRepository.claimJob(eq(jobId.toString()), eq(0), any(Instant.class))).thenReturn(0);

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).findByJobId(jobId.toString());
        verify(jobRepository).claimJob(eq(jobId.toString()), eq(0), any(Instant.class));
        verifyNoMoreInteractions(jobRepository);
        verifyNoInteractions(workspaceService, inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldMaterializeAndExecuteDesignOnlyJobInAttemptWorkspace() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        VerilatorOptions options = job.getVerilatorOptions();
        AttemptWorkspace attempt = attempt("attempt");
        String[] buildCommand = {"verilator", "--binary", "design.sv"};
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        when(parserService.resolveTopModule(attempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(commandBuilder.buildCommand(options, "design", false, false)).thenReturn(buildCommand);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "ok", 0));

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(optionsValidator).validate(options);
        verify(inputMaterializer).materialize(jobId, false, attempt.sandbox());
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verify(sanitizer, never()).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));
        verify(dockerExecutor).runBuild(eq(attempt.sandbox()), same(buildCommand), eq(true), eq(536870912L), eq(1.0), eq(120), eq(100000), eq(jobId.toString()));
        verify(outputPublisher).publish(jobId, attempt, "ok");
        verify(dockerExecutor, never()).runSimulation(any(), any(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString(), anyString());
        assertThat(completedOutcome(job)).isEqualTo(MAPPER.readTree("{\"passed\":true,\"exitCode\":0,\"needsSimulation\":false}"));
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldFailBeforeExecutionWhenWorkspaceCannotBeEstablished() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        IOException failure = new IOException("Failed to establish worker workspace");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenThrow(failure);

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);

        verify(jobRepository).retryAttempt(eq(jobId.toString()), eq(0), any(Instant.class));
        verifyNoInteractions(inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldUseFreshWorkspaceAndRematerializeEveryAttempt() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob firstDelivery = job(jobId, false);
        SimulationJob secondDelivery = job(jobId, false);
        secondDelivery.setRetryCount(1);
        AttemptWorkspace firstAttempt = attempt("attempt-1");
        AttemptWorkspace secondAttempt = attempt("attempt-2");
        RuntimeException firstFailure = new RuntimeException("first attempt failed");
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.of(firstDelivery), Optional.of(secondDelivery));
        when(jobRepository.claimJob(eq(jobId.toString()), eq(0), any(Instant.class))).thenReturn(1);
        when(jobRepository.claimJob(eq(jobId.toString()), eq(1), any(Instant.class))).thenReturn(1);
        when(workspaceService.createAttemptWorkspace()).thenReturn(firstAttempt, secondAttempt);
        when(parserService.resolveTopModule(firstAttempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(firstAttempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(parserService.resolveTopModule(secondAttempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(secondAttempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(commandBuilder.buildCommand(any(), eq("design"), eq(false), eq(false)))
                .thenReturn(new String[]{"verilator"});
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenThrow(firstFailure)
                .thenReturn(new ContainerResult(true, "ok", 0));

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(firstFailure);
        workerService.processJob(new JobMessage(jobId.toString()));

        verify(inputMaterializer).materialize(jobId, false, firstAttempt.sandbox());
        verify(inputMaterializer).materialize(jobId, false, secondAttempt.sandbox());
        verify(workspaceService).deleteAttemptWorkspace(firstAttempt);
        verify(workspaceService).deleteAttemptWorkspace(secondAttempt);
        completedOutcome(secondDelivery);
    }

    @Test
    void processJob_shouldRetrySecondToLastAttemptAndFailLastAttemptWithoutRethrowing() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob secondToLast = job(jobId, true);
        secondToLast.setRetryCount(1);
        SimulationJob last = job(jobId, true);
        last.setRetryCount(2);
        InputMaterializationException failure = new InputMaterializationException("testbench.sv", "storage lookup failed");
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.of(secondToLast), Optional.of(last));
        when(jobRepository.claimJob(eq(jobId.toString()), eq(1), any(Instant.class))).thenReturn(1);
        when(jobRepository.claimJob(eq(jobId.toString()), eq(2), any(Instant.class))).thenReturn(1);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt("retry-2"), attempt("retry-3"));
        doThrow(failure).when(inputMaterializer).materialize(eq(jobId), eq(true), any(Path.class));

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);
        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).retryAttempt(eq(jobId.toString()), eq(1), any(Instant.class));
        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(2),
                argThat(message -> message.contains("testbench.sv") && message.contains("storage lookup failed")), any(Instant.class));
        verifyNoInteractions(parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldStoreSafePermanentErrorWhenDependencyFailureIsUntrusted() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        job.setRetryCount(2);
        AttemptWorkspace attempt = attempt("unsafe-failure");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenThrow(new RuntimeException("credentials=storage-secret path=/private/attempt/design.sv"));

        workerService.processJob(new JobMessage(jobId.toString()));

        ArgumentCaptor<String> messageCaptor = ArgumentCaptor.forClass(String.class);
        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(2), messageCaptor.capture(), any(Instant.class));
        assertThat(messageCaptor.getValue()).isNotBlank().containsIgnoringCase("failed");
        assertThat(messageCaptor.getValue()).doesNotContain("credentials", "storage-secret", "/private/attempt");
    }

    @Test
    void processJob_shouldPreserveCompletedOutcomeWhenWorkspaceCleanupFails() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("cleanup-failure");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        doThrow(new IOException("cleanup failed")).when(workspaceService).deleteAttemptWorkspace(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "ok", 0));

        workerService.processJob(new JobMessage(jobId.toString()));

        completedOutcome(job);
    }

    @Test
    void processJob_shouldExecuteBinaryUvmTestbenchWithSimulationArguments() throws Exception {
        UUID jobId = UUID.randomUUID();
        VerilatorOptions options = new VerilatorOptions(BuildMode.BINARY, false, false, 0, false, false, 2, OptimizationLevel.O3,
                List.of(), List.of(), List.of(), List.of(), List.of("+seed=7", "+verbose"));
        SimulationJob job = job(jobId, true);
        job.setVerilatorOptions(options);
        AttemptWorkspace attempt = attempt("binary-testbench");
        String[] buildCommand = {"verilator", "--binary", "design.sv", "testbench.sv"};
        String[] simulationCommand = {"./obj_dir/Vtb", "+seed=7", "+verbose"};
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        when(parserService.resolveTopModule(attempt.sandbox().resolve("testbench.sv"))).thenReturn("tb");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("testbench.sv"))).thenReturn(true);
        when(commandBuilder.buildCommand(options, "tb", true, true)).thenReturn(buildCommand);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "build logs", 0));
        when(commandBuilder.simulationCommand("tb", options.simArgs())).thenReturn(simulationCommand);
        when(dockerExecutor.runSimulation(any(), any(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString(), anyString()))
                .thenReturn(new ContainerResult(true, "simulation logs", 0));

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(inputMaterializer).materialize(jobId, true, attempt.sandbox());
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));
        verify(dockerExecutor).runBuild(eq(attempt.sandbox()), same(buildCommand), eq(false), eq(536870912L), eq(1.0), eq(120), eq(100000), eq(jobId.toString()));
        verify(dockerExecutor).runSimulation(eq(attempt.sandbox()), same(simulationCommand), eq(536870912L), eq(1.0), eq(60), eq(100000), eq("build logs"), eq(jobId.toString()));
        verify(outputPublisher).publish(jobId, attempt, "simulation logs");
        completedOutcome(job);
    }

    @Test
    void processJob_shouldFailWithoutRetryWhenSimulationOutputIsUnsafe() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        job.setRetryCount(1);
        AttemptWorkspace attempt = attempt("unsafe-output");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "build logs", 0));
        doThrow(new UnsafeSimulationOutputException()).when(outputPublisher).publish(jobId, attempt, "build logs");

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(1), eq("Unsafe simulation output was rejected"), any(Instant.class));
        verify(jobRepository, never()).completeAttempt(anyString(), anyInt(), anyString(), any(Instant.class));
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldFailWithoutRetryOrWorkspaceWhenPersistedOptionsViolatePolicy() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        prepareClaim(job);
        doThrow(new SecurityPolicyViolationException("Unsupported Verilator option")).when(optionsValidator).validate(job.getVerilatorOptions());

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(0), eq("Unsupported Verilator option"), any(Instant.class));
        verifyNoInteractions(workspaceService, inputMaterializer, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldFailWithoutRetryOrDockerWhenMaterializedSourceViolatesPolicy() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, true);
        AttemptWorkspace attempt = attempt("unsafe-source");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        doNothing().when(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        doThrow(new SecurityPolicyViolationException("Native code is not supported")).when(sanitizer).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(0), eq("Native code is not supported"), any(Instant.class));
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verifyNoInteractions(parserService, commandBuilder, dockerExecutor, outputPublisher);
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldFailWithoutRetryOrDockerWhenUvmDesignHasNoTestbench() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("uvm-without-testbench");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        when(parserService.resolveTopModule(attempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("design.sv"))).thenReturn(true);

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).failAttempt(eq(jobId.toString()), eq(0), argThat(message -> message.contains("Testbench is required")), any(Instant.class));
        verifyNoInteractions(commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldCompleteWhenBuildResultDoesNotPass() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("failed-build");
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(false, "compile error", 2));

        workerService.processJob(new JobMessage(jobId.toString()));

        assertThat(completedOutcome(job)).isEqualTo(MAPPER.readTree("{\"passed\":false,\"exitCode\":2,\"needsSimulation\":false}"));
        verify(dockerExecutor, never()).runSimulation(any(), any(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString(), anyString());
        verify(outputPublisher).publish(jobId, attempt, "compile error");
    }

    private SimulationJob job(UUID jobId, boolean testbenchExpected) {
        return new SimulationJob(jobId.toString(), testbenchExpected, VerilatorOptions.defaults(), owner);
    }

    private SimulationJob stuckJob(int retryCount) {
        SimulationJob job = job(UUID.randomUUID(), false);
        job.setStatus(SimulationJob.JobStatus.RUNNING);
        job.setStartedAt(Instant.now().minusSeconds(300));
        job.setRetryCount(retryCount);
        return job;
    }

    private void prepareClaim(SimulationJob job) {
        when(jobRepository.findByJobId(job.getJobId())).thenReturn(Optional.of(job));
        when(jobRepository.claimJob(eq(job.getJobId()), eq(job.getRetryCount()), any(Instant.class))).thenReturn(1);
    }

    private void prepareDesignOnlyCommand(AttemptWorkspace attempt) throws IOException {
        when(parserService.resolveTopModule(attempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(commandBuilder.buildCommand(any(), eq("design"), eq(false), eq(false))).thenReturn(new String[]{"verilator"});
    }

    private JsonNode completedOutcome(SimulationJob job) throws IOException {
        ArgumentCaptor<String> outcomeCaptor = ArgumentCaptor.forClass(String.class);
        verify(jobRepository).completeAttempt(eq(job.getJobId()), eq(job.getRetryCount()), outcomeCaptor.capture(), any(Instant.class));
        return MAPPER.readTree(outcomeCaptor.getValue());
    }

    private AttemptWorkspace attempt(String name) throws IOException {
        Path root = Files.createDirectory(tempDir.resolve(name));
        return new AttemptWorkspace(root, Files.createDirectory(root.resolve("sandbox")), Files.createDirectory(root.resolve("publish")));
    }
}
