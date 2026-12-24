package io.panas.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class Settings {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path home;

    Settings(Path home) throws IOException {
        this.home = home;
        if (Files.isSymbolicLink(home)) {
            throw new IOException("unsafe");
        }
        Files.createDirectories(home);
        if (home.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
        }
    }

    Path state(String id) {
        return home.resolve(UUID.fromString(id).toString());
    }

    List<Pairing> load() throws IOException {
        List<Pairing> pairs = new ArrayList<>();
        try (var files = Files.list(home)) {
            for (Path dir : files.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                Path profile = dir.resolve("connection.json");
                if (!Files.isRegularFile(profile, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Pairing pair = JSON.readValue(profile.toFile(), Pairing.class);
                if (!state(pair.folder().id()).equals(dir)) {
                    throw new IOException("unsafe");
                }
                recover(pair);
                pairs.add(pair);
            }
        }
        return pairs;
    }

    private Path config(Pairing pair) {
        return state(pair.folder().id()).resolve("connection.json");
    }

    private Path intent(Pairing pair) {
        return state(pair.folder().id()).resolve("switch.json");
    }

    void save(Pairing pair) throws IOException {
        write(config(pair), pair);
    }

    void remove(Pairing pair) throws IOException {
        Files.delete(config(pair));
    }

    private void write(Path path, Pairing pair) throws IOException {
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "pairing", ".tmp");
        try {
            JSON.writeValue(temp.toFile(), pair);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static boolean overlaps(Path first, Path second) {
        return first.startsWith(second) || second.startsWith(first);
    }

    static boolean windowsMount(Folder folder) {
        return folder.onDemand() && System.getProperty("os.name").startsWith("Windows");
    }

    Pairing prepare(Folder folder, Pairing old, String hash, List<Pairing> others) throws IOException {
        Path path = folder.local();
        boolean same = old != null && old.folder().local().equals(path);
        if (!path.isAbsolute() || !path.equals(path.normalize()) || overlaps(home, path)
                || path.getParent() == null && !windowsMount(folder)
                || folder.name().isBlank() || folder.limitKiB() < 0
                || folder.onDemand() && folder.mode() == Mode.UPLOAD
                || folder.excludes().stream().anyMatch(p -> !LocalFiles.valid(p))) {
            throw new IOException("invalid");
        }
        if (windowsMount(folder)) {
            if (path.getNameCount() != 0 || !path.toString().matches("(?i)[a-z]:\\\\")
                    || !same && Files.exists(path)) {
                throw new IOException("emptyMount");
            }
        } else if (!same) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(path)
                    || !path.toRealPath().equals(path)) {
                throw new IOException("missing");
            }
            if (folder.onDemand() || old != null && !old.root().equals(path)) {
                requireEmpty(path);
            }
        }
        Path store = path;
        if (folder.onDemand()) {
            if (old != null && old.folder().onDemand()) {
                store = old.root();
            } else if (windowsMount(folder) && old == null) {
                store = state(folder.id()).resolve("cache");
            } else {
                store = (old == null ? path : old.root()).resolveSibling(".panasms-cache-" + folder.id());
                if (Files.exists(store, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("overlap");
                }
            }
        }
        if (folder.onDemand() && overlaps(store, path)) {
            throw new IOException("overlap");
        }
        for (Pairing other : others) {
            if (other.folder().id().equals(folder.id())) {
                continue;
            }
            for (Path candidate : List.of(path, store)) {
                if (overlaps(candidate, other.root()) || overlaps(candidate, other.folder().local())
                        || other.grantHash().equals(hash)) {
                    throw new IOException("overlap");
                }
            }
        }
        return new Pairing(folder, store.toString(), hash);
    }

    private static void requireEmpty(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            if (files.findAny().isPresent()) {
                throw new IOException("emptyMount");
            }
        }
    }

    void move(Pairing old, Pairing next) throws IOException {
        if (!old.root().equals(next.root())) {
            write(intent(old), next);
            relocate(old.root(), next.root());
        }
    }

    // The durable profile selects the authoritative location after a power loss.
    void recover(Pairing current) throws IOException {
        Path journal = intent(current);
        if (Files.exists(journal)) {
            Pairing pending = JSON.readValue(journal.toFile(), Pairing.class);
            if (!pending.root().equals(current.root()) && !marked(current.root()) && marked(pending.root())) {
                relocate(pending.root(), current.root());
            }
            Files.delete(journal);
        }
    }

    private static boolean marked(Path root) {
        return Files.isRegularFile(root.resolve(".panasms-drive-root"), LinkOption.NOFOLLOW_LINKS);
    }

    private static void relocate(Path source, Path destination) throws IOException {
        if (overlaps(source, destination) || !marked(source) || Files.isSymbolicLink(source)
                || Files.isSymbolicLink(destination)) {
            throw new IOException("unsafe");
        }
        if (!Files.getFileStore(source).equals(Files.getFileStore(destination.getParent()))) {
            throw new IOException("changeMount");
        }
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            requireEmpty(destination);
            if (System.getProperty("os.name").startsWith("Windows")) {
                Files.delete(destination);
            }
        }
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new IOException("changeMount", failure);
        }
    }
}
