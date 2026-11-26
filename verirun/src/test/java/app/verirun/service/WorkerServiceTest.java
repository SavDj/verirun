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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkerServiceTest {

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
    void recoverStuckJobs_shouldPersistResetBeforeQueuePublication() {
        SimulationJob stuckJob = job(UUID.randomUUID(), false);
        stuckJob.setStatus(SimulationJob.JobStatus.RUNNING);
        stuckJob.setStartedAt(Instant.now().minusSeconds(300));
        stuckJob.setRetryCount(1);
        List<SavedJobState> savedStates = captureSavedStates();
        when(jobRepository.findStuckJobs(any(Instant.class))).thenReturn(List.of(stuckJob));
        when(jobQueueService.enqueueJob(stuckJob.getJobId())).thenReturn(JobQueueService.PublicationResult.CONFIRMED);

        workerService.recoverStuckJobs();

        assertThat(savedStates).hasSize(1);
        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.PENDING);
        assertThat(saved.retryCount()).isEqualTo(1);
        assertThat(saved.startedAt()).isNull();
        InOrder order = inOrder(jobRepository, jobQueueService);
        order.verify(jobRepository).save(stuckJob);
        order.verify(jobQueueService).enqueueJob(stuckJob.getJobId());
    }

    @Test
    void processJob_shouldStopWhenJobDoesNotExist() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.empty());

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository).findByJobId(jobId.toString());
        verify(jobRepository, never()).claimJob(anyString(), any(Instant.class));
        verify(jobRepository, never()).save(any(SimulationJob.class));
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

        verify(jobRepository, never()).claimJob(anyString(), any(Instant.class));
        verify(jobRepository, never()).save(any(SimulationJob.class));
        verifyNoInteractions(workspaceService, inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher, jobQueueService);
    }

    @Test
    void processJob_shouldStopWhenClaimIsRejected() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        when(jobRepository.findByJobId(jobId.toString())).thenReturn(Optional.of(job));
        when(jobRepository.claimJob(eq(jobId.toString()), any(Instant.class))).thenReturn(0);

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(jobRepository, never()).save(any(SimulationJob.class));
        verifyNoInteractions(workspaceService, inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldMaterializeAndExecuteDesignOnlyJobInAttemptWorkspace() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        VerilatorOptions options = job.getVerilatorOptions();
        AttemptWorkspace attempt = attempt("attempt");
        String[] buildCommand = {"verilator", "--binary", "design.sv"};
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        when(parserService.resolveTopModule(attempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(commandBuilder.buildCommand(options, "design", false, false)).thenReturn(buildCommand);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "ok", 0));
        preparePublication();

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(optionsValidator).validate(options);
        verify(inputMaterializer).materialize(jobId, false, attempt.sandbox());
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verify(sanitizer, never()).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));
        verify(dockerExecutor).runBuild(eq(attempt.sandbox()), same(buildCommand), eq(true), eq(536870912L), eq(1.0), eq(120), eq(100000), eq(jobId.toString()));
        verify(outputPublisher).publish(jobId, attempt, "ok");
        verify(dockerExecutor, never()).runSimulation(any(), any(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString(), anyString());
        assertThat(savedStates).hasSize(1);
        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(saved.retryCount()).isZero();
        assertThat(saved.completedAt()).isNotNull();
        assertThat(saved.errorMessage()).isNull();
        assertThat(saved.resultJson()).contains("\"passed\":true", "\"logs\":\"ok\"");
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldFailBeforeExecutionWhenWorkspaceCannotBeEstablished() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        IOException failure = new IOException("Failed to establish worker workspace");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenThrow(failure);

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);

        assertRetryableState(savedStates.getFirst(), 1);
        verifyNoInteractions(inputMaterializer, parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldUseFreshWorkspaceAndRematerializeEveryAttempt() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace firstAttempt = attempt("attempt-1");
        AttemptWorkspace secondAttempt = attempt("attempt-2");
        RuntimeException firstFailure = new RuntimeException("first attempt failed");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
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
        preparePublication();

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(firstFailure);
        workerService.processJob(new JobMessage(jobId.toString()));

        verify(inputMaterializer).materialize(jobId, false, firstAttempt.sandbox());
        verify(inputMaterializer).materialize(jobId, false, secondAttempt.sandbox());
        verify(workspaceService).deleteAttemptWorkspace(firstAttempt);
        verify(workspaceService).deleteAttemptWorkspace(secondAttempt);
        assertThat(savedStates).hasSize(2);
        assertRetryableState(savedStates.get(0), 1);
        assertThat(savedStates.get(1).status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(savedStates.get(1).retryCount()).isEqualTo(1);
    }

    @Test
    void processJob_shouldPersistRetrySequenceAndSafePermanentMaterializationFailure() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, true);
        AttemptWorkspace firstAttempt = attempt("retry-1");
        AttemptWorkspace secondAttempt = attempt("retry-2");
        AttemptWorkspace thirdAttempt = attempt("retry-3");
        InputMaterializationException failure = new InputMaterializationException("testbench.sv", "storage lookup failed");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(firstAttempt, secondAttempt, thirdAttempt);
        doThrow(failure).when(inputMaterializer).materialize(eq(jobId), eq(true), any(Path.class));

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);
        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);
        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);

        assertThat(savedStates).hasSize(3);
        assertRetryableState(savedStates.get(0), 1);
        assertRetryableState(savedStates.get(1), 2);
        SavedJobState permanent = savedStates.get(2);
        assertThat(permanent.retryCount()).isEqualTo(2);
        assertThat(permanent.status()).isEqualTo(SimulationJob.JobStatus.FAILED);
        assertThat(permanent.completedAt()).isNotNull();
        assertThat(permanent.errorMessage()).contains("testbench.sv", "storage lookup failed");
        verifyNoInteractions(parserService, commandBuilder, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldPersistSafePermanentErrorWhenDependencyFailureIsUntrusted() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        job.setRetryCount(2);
        AttemptWorkspace attempt = attempt("unsafe-failure");
        RuntimeException failure = new RuntimeException("credentials=storage-secret path=/private/attempt/design.sv");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString())).thenThrow(failure);

        assertThatThrownBy(() -> workerService.processJob(new JobMessage(jobId.toString()))).isSameAs(failure);

        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.FAILED);
        assertThat(saved.completedAt()).isNotNull();
        assertThat(saved.errorMessage()).isNotBlank().containsIgnoringCase("failed");
        assertThat(saved.errorMessage()).doesNotContain("credentials", "storage-secret", "/private/attempt");
    }

    @Test
    void processJob_shouldPreserveCompletedOutcomeWhenWorkspaceCleanupFails() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("cleanup-failure");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        doThrow(new IOException("cleanup failed")).when(workspaceService).deleteAttemptWorkspace(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "ok", 0));
        preparePublication();

        workerService.processJob(new JobMessage(jobId.toString()));

        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(saved.completedAt()).isNotNull();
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
        List<SavedJobState> savedStates = captureSavedStates();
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
        preparePublication();

        workerService.processJob(new JobMessage(jobId.toString()));

        verify(inputMaterializer).materialize(jobId, true, attempt.sandbox());
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));
        verify(dockerExecutor).runBuild(eq(attempt.sandbox()), same(buildCommand), eq(false), eq(536870912L), eq(1.0), eq(120), eq(100000), eq(jobId.toString()));
        verify(dockerExecutor).runSimulation(eq(attempt.sandbox()), same(simulationCommand), eq(536870912L), eq(1.0), eq(60), eq(100000), eq("build logs"), eq(jobId.toString()));
        assertThat(savedStates.getFirst().status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(savedStates.getFirst().resultJson()).contains("\"logs\":\"simulation logs\"");
    }

    @Test
    void processJob_shouldStorePublishedLogsIncludingPublisherNotes() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("published-logs");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "build logs", 0));
        when(outputPublisher.publish(jobId, attempt, "build logs")).thenReturn("build logs\n[VeriRun] Waveform not saved");

        workerService.processJob(new JobMessage(jobId.toString()));

        assertThat(savedStates.getFirst().status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(savedStates.getFirst().resultJson()).contains("\"logs\":\"build logs\\n[VeriRun] Waveform not saved\"");
    }

    @Test
    void processJob_shouldFailWithoutRetryWhenSimulationOutputIsUnsafe() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("unsafe-output");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(true, "build logs", 0));
        when(outputPublisher.publish(jobId, attempt, "build logs")).thenThrow(new UnsafeSimulationOutputException());

        workerService.processJob(new JobMessage(jobId.toString()));

        assertThat(savedStates).hasSize(1);
        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.FAILED);
        assertThat(saved.retryCount()).isZero();
        assertThat(saved.completedAt()).isNotNull();
        assertThat(saved.errorMessage()).isEqualTo("Unsafe simulation output was rejected");
        assertThat(saved.resultJson()).isNull();
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldFailWithoutRetryOrWorkspaceWhenPersistedOptionsViolatePolicy() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        doThrow(new SecurityPolicyViolationException("Unsupported Verilator option")).when(optionsValidator).validate(job.getVerilatorOptions());

        workerService.processJob(new JobMessage(jobId.toString()));

        assertThat(savedStates).hasSize(1);
        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.FAILED);
        assertThat(saved.retryCount()).isZero();
        assertThat(saved.completedAt()).isNotNull();
        assertThat(saved.errorMessage()).isEqualTo("Unsupported Verilator option");
        verifyNoInteractions(workspaceService, inputMaterializer, dockerExecutor, outputPublisher);
    }

    @Test
    void processJob_shouldFailWithoutRetryOrDockerWhenMaterializedSourceViolatesPolicy() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, true);
        AttemptWorkspace attempt = attempt("unsafe-source");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        doNothing().when(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        doThrow(new SecurityPolicyViolationException("Native code is not supported")).when(sanitizer).sanitizeFile(attempt.sandbox().resolve("testbench.sv"));

        workerService.processJob(new JobMessage(jobId.toString()));

        assertThat(savedStates).hasSize(1);
        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.FAILED);
        assertThat(saved.retryCount()).isZero();
        assertThat(saved.errorMessage()).isEqualTo("Native code is not supported");
        verify(sanitizer).sanitizeFile(attempt.sandbox().resolve("design.sv"));
        verifyNoInteractions(parserService, commandBuilder, dockerExecutor, outputPublisher);
        verify(workspaceService).deleteAttemptWorkspace(attempt);
    }

    @Test
    void processJob_shouldCompleteWhenBuildResultDoesNotPass() throws Exception {
        UUID jobId = UUID.randomUUID();
        SimulationJob job = job(jobId, false);
        AttemptWorkspace attempt = attempt("failed-build");
        List<SavedJobState> savedStates = captureSavedStates();
        prepareClaim(job);
        when(workspaceService.createAttemptWorkspace()).thenReturn(attempt);
        prepareDesignOnlyCommand(attempt);
        when(dockerExecutor.runBuild(any(), any(), anyBoolean(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString()))
                .thenReturn(new ContainerResult(false, "compile error", 2));
        preparePublication();

        workerService.processJob(new JobMessage(jobId.toString()));

        SavedJobState saved = savedStates.getFirst();
        assertThat(saved.status()).isEqualTo(SimulationJob.JobStatus.COMPLETED);
        assertThat(saved.retryCount()).isZero();
        assertThat(saved.errorMessage()).isNull();
        assertThat(saved.resultJson()).contains("\"passed\":false", "\"logs\":\"compile error\"", "\"exitCode\":2");
        verify(dockerExecutor, never()).runSimulation(any(), any(), anyLong(), anyDouble(), anyInt(), anyInt(), anyString(), anyString());
        verify(outputPublisher).publish(jobId, attempt, "compile error");
    }

    private SimulationJob job(UUID jobId, boolean testbenchExpected) {
        return new SimulationJob(jobId.toString(), testbenchExpected, VerilatorOptions.defaults(), owner);
    }

    private void prepareClaim(SimulationJob job) {
        when(jobRepository.findByJobId(job.getJobId())).thenReturn(Optional.of(job));
        when(jobRepository.claimJob(eq(job.getJobId()), any(Instant.class))).thenReturn(1);
    }

    private void prepareDesignOnlyCommand(AttemptWorkspace attempt) throws IOException {
        when(parserService.resolveTopModule(attempt.sandbox().resolve("design.sv"))).thenReturn("design");
        when(parserService.detectUvmUsage(attempt.sandbox().resolve("design.sv"))).thenReturn(false);
        when(commandBuilder.buildCommand(any(), eq("design"), eq(false), eq(false))).thenReturn(new String[]{"verilator"});
    }

    private void preparePublication() throws IOException {
        when(outputPublisher.publish(any(), any(), anyString())).thenAnswer(invocation -> invocation.getArgument(2));
    }

    private AttemptWorkspace attempt(String name) throws IOException {
        Path root = Files.createDirectory(tempDir.resolve(name));
        return new AttemptWorkspace(root, Files.createDirectory(root.resolve("sandbox")), Files.createDirectory(root.resolve("publish")));
    }

    private List<SavedJobState> captureSavedStates() {
        List<SavedJobState> savedStates = new ArrayList<>();
        when(jobRepository.save(any(SimulationJob.class))).thenAnswer(invocation -> {
            SimulationJob job = invocation.getArgument(0);
            savedStates.add(new SavedJobState(job.getStatus(), job.getRetryCount(), job.getStartedAt(), job.getCompletedAt(), job.getErrorMessage(), job.getResultJson()));
            return job;
        });
        return savedStates;
    }

    private void assertRetryableState(SavedJobState state, int expectedRetryCount) {
        assertThat(state.retryCount()).isEqualTo(expectedRetryCount);
        assertThat(state.status()).isEqualTo(SimulationJob.JobStatus.PENDING);
        assertThat(state.startedAt()).isNull();
        assertThat(state.completedAt()).isNull();
    }

    private record SavedJobState(SimulationJob.JobStatus status, Integer retryCount, Instant startedAt,
                                 Instant completedAt, String errorMessage, String resultJson) {
    }
}
