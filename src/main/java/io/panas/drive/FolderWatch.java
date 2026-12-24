package io.panas.drive;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

final class FolderWatch implements AutoCloseable {
    private final WatchService service;

    FolderWatch(Path root, List<String> excludes, Runnable dirty) throws IOException {
        service = root.getFileSystem().newWatchService();
        Thread.ofPlatform().daemon().name("drive-watch").start(() -> {
            try (service) {
                register(root, root, excludes);
                while (!Thread.currentThread().isInterrupted()) {
                    WatchKey key = service.take();
                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                            dirty.run();
                            continue;
                        }
                        Path path = ((Path) key.watchable()).resolve((Path) event.context());
                        if (skip(root, path, excludes)) {
                            continue;
                        }
                        dirty.run();
                        if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE
                                && Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                            register(root, path, excludes);
                        }
                    }
                    key.reset();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (IOException | ClosedWatchServiceException ex) {
                // A periodic full reconciliation also covers unsupported or exhausted watch queues.
                dirty.run();
            }
        });
    }

    private boolean skip(Path root, Path path, List<String> excludes) {
        return LocalFiles.excluded(root.relativize(path).toString().replace(java.io.File.separatorChar, '/'), excludes);
    }

    private void register(Path root, Path start, List<String> excludes) throws IOException {
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                if (skip(root, directory, excludes)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                directory.register(service, StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    @Override
    public void close() throws IOException {
        service.close();
    }
}
