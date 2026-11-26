package app.verirun.service;

import app.verirun.exception.UnsafeSimulationOutputException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

@Service
public class SandboxFileValidator {

    public FileChannel openRegularFile(Path sandbox, Path candidate) {
        try {
            Path file = containedPath(sandbox, candidate);
            if (!attributes(file).isRegularFile()) {
                throw new UnsafeSimulationOutputException();
            }
            return FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            throw new UnsafeSimulationOutputException(e);
        }
    }

    public Path requireDirectory(Path sandbox, Path candidate) throws NoSuchFileException {
        try {
            Path directory = containedPath(sandbox, candidate);
            if (!attributes(directory).isDirectory()) {
                throw new UnsafeSimulationOutputException();
            }
            return directory;
        } catch (NoSuchFileException e) {
            throw e;
        } catch (IOException e) {
            throw new UnsafeSimulationOutputException(e);
        }
    }

    private Path containedPath(Path sandbox, Path candidate) throws IOException {
        Path root = sandbox.toAbsolutePath().normalize();
        Path target = candidate.toAbsolutePath().normalize();

        if (!attributes(root).isDirectory() || !target.startsWith(root) || target.equals(root)) {
            throw new UnsafeSimulationOutputException();
        }

        for (Path parent = target.getParent(); !parent.equals(root); parent = parent.getParent()) {
            if (!attributes(parent).isDirectory()) {
                throw new UnsafeSimulationOutputException();
            }
        }

        return target;
    }

    private BasicFileAttributes attributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }
}
