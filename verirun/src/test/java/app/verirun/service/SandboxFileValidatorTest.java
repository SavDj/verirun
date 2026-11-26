package app.verirun.service;

import app.verirun.exception.UnsafeSimulationOutputException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SandboxFileValidatorTest {

    private final SandboxFileValidator validator = new SandboxFileValidator();

    @TempDir
    Path tempDir;

    @Test
    void openRegularFile_shouldReturnOpenChannelForContainedRegularFile() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path file = Files.writeString(sandbox.resolve("trace.vcd"), "waveform");

        try (FileChannel channel = validator.openRegularFile(sandbox, file)) {
            ByteBuffer bytes = ByteBuffer.allocate(8);
            channel.read(bytes);
            assertThat(new String(bytes.array(), StandardCharsets.UTF_8)).isEqualTo("waveform");
        }
    }

    @Test
    void requireDirectory_shouldReturnContainedDirectory() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path directory = Files.createDirectories(sandbox.resolve("obj_dir/nested"));

        assertThat(validator.requireDirectory(sandbox, directory)).isEqualTo(directory);
    }

    @Test
    void validator_shouldRejectLexicalEscape() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Files.writeString(tempDir.resolve("outside.vcd"), "victim");

        assertUnsafe(() -> validator.openRegularFile(sandbox, sandbox.resolve("../outside.vcd")));
    }

    @Test
    void validator_shouldRejectFinalSymlink() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path victim = Files.writeString(tempDir.resolve("victim"), "outside secret");
        Path link = Files.createSymbolicLink(sandbox.resolve("trace.vcd"), victim);

        assertUnsafe(() -> validator.openRegularFile(sandbox, link));
    }

    @Test
    void validator_shouldRejectIntermediateSymlink() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path outside = Files.createDirectory(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("model.cpp"), "outside secret");
        Path link = Files.createSymbolicLink(sandbox.resolve("obj_dir"), outside);

        assertUnsafe(() -> validator.openRegularFile(sandbox, link.resolve("model.cpp")));
        assertUnsafe(() -> validator.requireDirectory(sandbox, link));
    }

    @Test
    void validator_shouldRejectFileAndDirectoryTypeMismatches() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path file = Files.writeString(sandbox.resolve("file"), "content");
        Path directory = Files.createDirectory(sandbox.resolve("directory"));

        assertUnsafe(() -> validator.openRegularFile(sandbox, directory));
        assertUnsafe(() -> validator.requireDirectory(sandbox, file));
    }

    @Test
    void openRegularFile_shouldRejectFifoWithoutBlocking() throws Exception {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));
        Path fifo = sandbox.resolve("trace.vcd");
        assertThat(new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor()).isZero();

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertUnsafe(() -> validator.openRegularFile(sandbox, fifo)));
    }

    @Test
    void validator_shouldRejectSymlinkedSandboxRoot() throws IOException {
        Path realSandbox = Files.createDirectory(tempDir.resolve("real-sandbox"));
        Files.writeString(realSandbox.resolve("trace.vcd"), "waveform");
        Path sandboxAlias = Files.createSymbolicLink(tempDir.resolve("sandbox-alias"), realSandbox);

        assertUnsafe(() -> validator.openRegularFile(sandboxAlias, sandboxAlias.resolve("trace.vcd")));
    }

    @Test
    void requireDirectory_shouldPreserveMissingDirectorySignal() throws IOException {
        Path sandbox = Files.createDirectory(tempDir.resolve("sandbox"));

        assertThatThrownBy(() -> validator.requireDirectory(sandbox, sandbox.resolve("missing")))
                .isInstanceOf(NoSuchFileException.class);
    }

    private void assertUnsafe(ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOf(UnsafeSimulationOutputException.class)
                .hasMessage("Unsafe simulation output was rejected");
    }
}
