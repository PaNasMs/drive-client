package io.panas.drive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class VirtualDrive implements AutoCloseable {
    @FunctionalInterface
    interface Loader {
        void fetch(Entry entry) throws IOException;
    }

    final Path mount;
    final Path cache;
    final boolean readOnly;
    private final Path journal;
    private final Loader loader;
    private final Object journalLock = new Object();
    private volatile Map<String, Entry> entries = Map.of();
    private volatile Map<String, String> tombstones;
    private volatile MountFilesystem filesystem;

    VirtualDrive(Path mount, Path cache, boolean readOnly, Loader loader) throws IOException {
        this(mount, cache, readOnly, loader, cache.toAbsolutePath().normalize().resolveSibling(
                cache.toAbsolutePath().normalize().getFileName() + ".deletions"));
    }

    VirtualDrive(Path mount, Path cache, boolean readOnly, Loader loader, Path journal) throws IOException {
        this.mount = mount.toAbsolutePath().normalize();
        this.cache = cache.toAbsolutePath().normalize();
        this.readOnly = readOnly;
        this.loader = loader;
        if (this.cache.startsWith(this.mount) || this.mount.startsWith(this.cache)) {
            throw new IOException("Mount and cache must be separate directories");
        }
        Files.createDirectories(this.cache);
        this.journal = journal.toAbsolutePath().normalize();
        if (this.journal.startsWith(this.mount) || this.journal.startsWith(this.cache)
                || Files.isSymbolicLink(this.cache)) {
            throw new IOException("Cache and deletion journal require separate real paths");
        }
        Files.createDirectories(this.journal.getParent());
        Map<String, String> recovered = new HashMap<>();
        if (Files.exists(this.journal)) {
            for (String line : Files.readAllLines(this.journal)) {
                int separator = line.indexOf('\t');
                if (separator <= 0) {
                    throw new IOException("Invalid deletion journal");
                }
                String path = line.substring(0, separator);
                local(path);
                recovered.put(path, line.substring(separator + 1));
            }
        }
        tombstones = Map.copyOf(recovered);
    }

    void refresh(Map<String, Entry> snapshot) throws IOException {
        Map<String, Entry> checked = new HashMap<>();
        for (Map.Entry<String, Entry> item : snapshot.entrySet()) {
            if (reserved(item.getKey())) {
                continue;
            }
            local(item.getKey());
            if (item.getKey().isEmpty() || !item.getKey().equals(item.getValue().path())) {
                throw new IOException("Invalid catalog path: " + item.getKey());
            }
            if (!item.getValue().deleted()) {
                checked.put(item.getKey(), item.getValue());
            }
        }
        synchronized (journalLock) {
            entries = Map.copyOf(checked);
        }
    }

    Map<String, String> deleted() {
        return tombstones;
    }

    void acknowledgeDeleted(String path) throws IOException {
        synchronized (journalLock) {
            Map<String, String> next = new HashMap<>(tombstones);
            if (next.remove(path) != null) {
                save(next);
                Map<String, Entry> remaining = new HashMap<>(entries);
                remaining.remove(path);
                entries = Map.copyOf(remaining);
            }
        }
    }

    boolean busy(String path) {
        MountFilesystem current = filesystem;
        return current != null && current.busy(path);
    }

    void start() throws IOException {
        MountFilesystem candidate;
        synchronized (this) {
            if (filesystem != null) {
                throw new IOException("Drive is already started");
            }
            try {
                candidate = new MountFilesystem(this);
            } catch (RuntimeException | LinkageError failure) {
                throw new IOException("Failed to load the FUSE runtime", failure);
            }
            filesystem = candidate;
        }
        try {
            candidate.start();
        } catch (IOException failure) {
            try {
                close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        MountFilesystem current;
        synchronized (this) {
            current = filesystem;
        }
        if (current != null) {
            current.stop();
            synchronized (this) {
                filesystem = null;
            }
        }
    }

    Path local(String path) throws IOException {
        Path result = cache;
        if (reserved(path)) {
            throw new java.nio.file.AccessDeniedException(path);
        }
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")
                        || part.indexOf('\\') >= 0 || part.indexOf(':') >= 0
                        || part.chars().anyMatch(Character::isISOControl)) {
                    throw new IOException("Invalid relative path: " + path);
                }
                result = result.resolve(part);
                if (Files.isSymbolicLink(result)) {
                    throw new IOException("Symbolic link in cache: " + path);
                }
            }
        }
        return result;
    }

    private static boolean reserved(String path) {
        for (String part : path.split("/", -1)) {
            String lower = part.toLowerCase(Locale.ROOT);
            if (lower.equals(".git") || lower.startsWith(".panasms-")) {
                return true;
            }
        }
        return false;
    }

    boolean hidden(String path) {
        for (String current = path; !current.isEmpty();) {
            if (tombstones.containsKey(current)) {
                return true;
            }
            int separator = current.lastIndexOf('/');
            current = separator < 0 ? "" : current.substring(0, separator);
        }
        return false;
    }

    Entry remote(String path) {
        return hidden(path) ? null : entries.get(path);
    }

    Set<String> children(String path) throws IOException {
        String prefix = path.isEmpty() ? "" : path + "/";
        Set<String> names = new HashSet<>();
        for (String name : entries.keySet()) {
            if (name.startsWith(prefix) && name.length() > prefix.length()) {
                String relative = name.substring(prefix.length());
                int separator = relative.indexOf('/');
                names.add(separator < 0 ? relative : relative.substring(0, separator));
            }
        }
        Path directory = local(path);
        if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            try (var files = Files.list(directory)) {
                files.filter(file -> !Files.isSymbolicLink(file) && !reserved(file.getFileName().toString()))
                        .forEach(file -> names.add(file.getFileName().toString()));
            }
        }
        names.removeIf(name -> hidden(prefix + name) && !Files.exists(directory.resolve(name)));
        return names;
    }

    Path hydrate(String path) throws IOException {
        Path local = local(path);
        if (!Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
            Entry entry = remote(path);
            if (entry == null || hidden(path)) {
                throw new java.nio.file.NoSuchFileException(path);
            }
            if (entry.directory()) {
                Files.createDirectories(local);
            } else {
                loader.fetch(entry);
                if (!Files.isRegularFile(local(path), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Loader did not materialize " + path);
                }
            }
        }
        return local;
    }

    void hydrateTree(String path) throws IOException {
        if (Files.isDirectory(hydrate(path), LinkOption.NOFOLLOW_LINKS)) {
            for (String child : children(path)) {
                hydrateTree(path + "/" + child);
            }
        }
    }

    void mutate(String path, boolean tree, Change change) throws IOException {
        synchronized (journalLock) {
            Map<String, String> former = tombstones;
            Map<String, String> next = new HashMap<>(former);
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                String name = item.getKey();
                if (name.equals(path) || tree && name.startsWith(path + "/")) {
                    next.putIfAbsent(name, item.getValue().revision());
                }
            }
            if (!next.equals(former)) {
                save(next);
            }
            try {
                change.apply();
            } catch (IOException | RuntimeException failure) {
                if (!next.equals(former)) {
                    try {
                        save(former);
                    } catch (IOException rollback) {
                        failure.addSuppressed(rollback);
                    }
                }
                throw failure;
            }
        }
    }

    private void save(Map<String, String> next) throws IOException {
        Path staging = Files.createTempFile(journal.getParent(), "panas-deletions-", ".tmp");
        try {
            List<String> contents = new ArrayList<>();
            for (Map.Entry<String, String> entry : next.entrySet()) {
                contents.add(entry.getKey() + "\t" + entry.getValue());
            }
            Files.write(staging, contents);
            Files.move(staging, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            tombstones = Map.copyOf(next);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    @FunctionalInterface
    interface Change {
        void apply() throws IOException;
    }
}
