package com.emall.testsupport;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

final class ProcessFiles {
    private ProcessFiles() {
    }

    // Windows can signal process exit before the last handle has been released.
    static void awaitRelease(Path path) throws IOException, InterruptedException {
        if (!System.getProperty("os.name").startsWith("Windows") || Files.notExists(path)) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (var files = Files.walk(path)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                while (true) {
                    try (var ignored = Files.newByteChannel(file, StandardOpenOption.READ,
                            com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ,
                            com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE)) {
                        break;
                    } catch (NoSuchFileException removed) {
                        break;
                    } catch (FileSystemException busy) {
                        if (System.nanoTime() >= deadline) {
                            throw busy;
                        }
                        Thread.sleep(25);
                    }
                }
            }
        }
    }
}
