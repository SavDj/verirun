package app.verirun.service;

import app.verirun.exception.UnsafeSimulationOutputException;
import app.verirun.service.WorkerWorkspaceService.AttemptWorkspace;
import app.verirun.storage.SimulationStorageService;
import app.verirun.storage.SimulationStorageService.Output;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Service
public class SimulationOutputPublisher {

    private static final long MEBIBYTE = 1024 * 1024;

    private final SandboxFileValidator fileValidator;
    private final SimulationStorageService storageService;
    private final long maxWaveformBytes;
    private final long maxModelBytes;
    private final int maxModelFiles;

    public SimulationOutputPublisher(SandboxFileValidator fileValidator, SimulationStorageService storageService, @Value("${app.worker.max-waveform-bytes}") long maxWaveformBytes, @Value("${app.worker.max-model-bytes}") long maxModelBytes, @Value("${app.worker.max-model-files}") int maxModelFiles) {
        this.fileValidator = fileValidator;
        this.storageService = storageService;
        this.maxWaveformBytes = maxWaveformBytes;
        this.maxModelBytes = maxModelBytes;
        this.maxModelFiles = maxModelFiles;
    }

    public String publish(UUID jobId, AttemptWorkspace workspace, String dockerLogs) throws IOException {
        List<String> notes = new ArrayList<>();
        Optional<Path> waveform = stageWaveform(workspace, notes);
        Optional<Path> model = stageModel(workspace, notes);

        String logs = dockerLogs + notes.stream().map(note -> "\n[VeriRun] " + note).collect(Collectors.joining());
        Path logFile = workspace.publish().resolve(Output.SIMULATION_LOG.fileName());
        Files.writeString(logFile, logs, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);

        storageService.uploadOutput(jobId, Output.SIMULATION_LOG, logFile);
        waveform.ifPresent(file -> storageService.uploadOutput(jobId, Output.WAVEFORM, file));
        model.ifPresent(file -> storageService.uploadOutput(jobId, Output.MODEL, file));

        return logs;
    }

    private Optional<Path> stageWaveform(AttemptWorkspace workspace, List<String> notes) throws IOException {
        List<Path> candidates = listWaveforms(workspace.sandbox());

        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        if (candidates.size() > 1) {
            notes.add("Waveform not saved: more than one .vcd file was produced.");
            return Optional.empty();
        }

        try (FileChannel source = fileValidator.openRegularFile(workspace.sandbox(), candidates.getFirst())) {
            if (source.size() > maxWaveformBytes) {
                notes.add("Waveform not saved: it is larger than the " + maxWaveformBytes / MEBIBYTE + " MiB limit.");
                return Optional.empty();
            }

            Path stagedWaveform = workspace.publish().resolve(Output.WAVEFORM.fileName());
            try (OutputStream target = Files.newOutputStream(stagedWaveform, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                Channels.newInputStream(source).transferTo(target);
            }
            return Optional.of(stagedWaveform);
        }
    }

    private List<Path> listWaveforms(Path sandbox) {
        try (Stream<Path> entries = Files.list(sandbox)) {
            return entries.filter(entry -> entry.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".vcd")).toList();
        } catch (IOException | UncheckedIOException e) {
            throw new UnsafeSimulationOutputException(e);
        }
    }

    private Optional<Path> stageModel(AttemptWorkspace workspace, List<String> notes) throws IOException {
        Path modelDirectory;
        try {
            modelDirectory = fileValidator.requireDirectory(workspace.sandbox(), workspace.sandbox().resolve("obj_dir"));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        }

        ModelFiles modelFiles = new ModelFiles();
        try {
            Files.walkFileTree(modelDirectory, modelFiles);
        } catch (IOException e) {
            throw new UnsafeSimulationOutputException(e);
        }

        if (modelFiles.overLimit) {
            notes.add("Model not saved: obj_dir is larger than the limit of " + maxModelFiles + " files or " + maxModelBytes / MEBIBYTE + " MiB.");
            return Optional.empty();
        }

        Path stagedModel = workspace.publish().resolve(Output.MODEL.fileName());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(stagedModel, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            for (Path file : modelFiles.files) {
                Path relative = modelDirectory.relativize(file);
                String entryName = relative.toString().replace(relative.getFileSystem().getSeparator(), "/");

                if (entryName.contains("\\")) {
                    throw new UnsafeSimulationOutputException();
                }

                try (FileChannel source = fileValidator.openRegularFile(workspace.sandbox(), file)) {
                    zip.putNextEntry(new ZipEntry(entryName));
                    Channels.newInputStream(source).transferTo(zip);
                    zip.closeEntry();
                }
            }
        }
        return Optional.of(stagedModel);
    }

    private final class ModelFiles extends SimpleFileVisitor<Path> {

        private final List<Path> files = new ArrayList<>();
        private long totalBytes;
        private boolean overLimit;

        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (!attributes.isRegularFile()) {
                throw new UnsafeSimulationOutputException();
            }

            files.add(file);
            totalBytes += attributes.size();
            overLimit = files.size() > maxModelFiles || totalBytes > maxModelBytes;

            return overLimit ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
        }
    }
}
