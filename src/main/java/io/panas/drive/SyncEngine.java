package io.panas.drive;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

final class SyncEngine implements AutoCloseable {
    private static final String DIRECTORY = LocalFiles.DIRECTORY;
    private static final String ROOT_MARKER = ".panasms-drive-root";
    private final Folder folder;
    private final Path root;
    private final Remote remote;
    private final Index index;
    private final String rootId;
    private Predicate<String> busy = path -> false;
    private BiConsumer<String, String> activity = (operation, path) -> { };

    SyncEngine(Folder folder, Path root, Path state, Remote remote) throws IOException {
        this.folder = folder;
        this.root = root.toAbsolutePath().normalize();
        this.remote = remote;
        Files.createDirectories(state);
        index = new Index(state.resolve("index.sqlite"));
        try {
            String savedId = index.value("root");
            if (savedId.isEmpty() && folder.onDemand()) {
                Files.createDirectories(this.root);
            }
            if (savedId.isEmpty()) {
                validateRoot();
                Path marker = this.root.resolve(ROOT_MARKER);
                if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                    Files.writeString(marker, UUID.randomUUID().toString(),
                            java.nio.file.StandardOpenOption.CREATE_NEW);
                }
                savedId = readRootMarker();
                UUID.fromString(savedId);
                index.value("root", savedId);
            }
            rootId = savedId;
        } catch (IOException | RuntimeException ex) {
            index.close();
            throw ex;
        }
    }

    synchronized void setBusy(Predicate<String> busy) {
        this.busy = Objects.requireNonNull(busy);
    }

    synchronized void setActivity(BiConsumer<String, String> activity) {
        this.activity = Objects.requireNonNull(activity);
    }

    synchronized Map<String, Entry> cachedEntries() throws IOException {
        return Map.copyOf(visible(index.remoteEntries(), Map.of()));
    }

    synchronized Map<String, Entry> sync() throws IOException {
        return sync(Map.of(), path -> { });
    }

    synchronized Map<String, Entry> sync(Map<String, String> deletions, DeleteAcknowledgement acknowledgement)
            throws IOException {
        Map<String, Entry> entries = index.remoteEntries();
        if (folder.paused()) {
            return visible(entries, Map.of());
        }
        checkRoot();
        refresh();
        entries = index.remoteEntries();
        Map<String, String> local = scanLocal();
        Map<String, Index.Baseline> baselines = index.baselines();
        Map<String, Entry> visible = visible(entries, local);
        Set<String> blocked = blocked(entries, local);
        Set<String> paths = new HashSet<>(local.keySet());
        paths.addAll(visible.keySet());
        paths.addAll(baselines.keySet());
        paths.addAll(deletions.keySet());
        long missing = baselines.entrySet().stream()
                .filter(row -> visible.containsKey(row.getKey()) && !local.containsKey(row.getKey()))
                .filter(row -> !deletions.containsKey(row.getKey()))
                .filter(row -> !filtered(row.getKey(), blocked))
                .count();
        boolean protectDeletes = !folder.onDemand() && folder.mode() != Mode.DOWNLOAD
                && (missing >= 20 || missing >= 5 && missing * 2 >= baselines.size());
        List<String> ordered = new ArrayList<>(paths);
        ordered.sort(Comparator.comparingInt(SyncEngine::depth).thenComparing(path -> path));
        List<String> pendingDeletes = new ArrayList<>();
        IOException failure = null;
        for (String path : ordered) {
            if (filtered(path, blocked) || busy.test(path)) {
                continue;
            }
            Entry entry = entries.get(path);
            Index.Baseline baseline = baselines.get(path);
            String current = local.get(path);
            boolean explicit = deletions.containsKey(path) && current == null;
            boolean implicit = current == null && baseline != null && !folder.onDemand();
            if (folder.mode() != Mode.DOWNLOAD
                    && (explicit || implicit && entry != null && entry.revision().equals(baseline.revision()))) {
                pendingDeletes.add(path);
                continue;
            }
            if (entry == null && baseline != null && current != null && !deletions.containsKey(path)) {
                pendingDeletes.add(path);
                continue;
            }
            try {
                String deletedRevision = deletions.get(path);
                if (deletedRevision != null && current != null) {
                    reconcileRecreated(path, entry, current, deletedRevision, visible);
                    acknowledgement.accept(path);
                } else {
                    reconcile(path, entry, current, baseline, visible);
                }
            } catch (RemoteFailure ex) {
                if (ex.status() != 409) {
                    throw ex;
                }
                failure = accumulate(failure, ex);
            } catch (IOException ex) {
                failure = accumulate(failure, ex);
            }
        }
        pendingDeletes.sort(Comparator.comparingInt(SyncEngine::depth).reversed().thenComparing(path -> path));
        Set<String> changedDirectories = new HashSet<>();
        for (String path : pendingDeletes) {
            if (busy.test(path) || failure != null) {
                continue;
            }
            try {
                Entry entry = entries.get(path);
                String current = local.get(path);
                Index.Baseline baseline = baselines.get(path);
                String explicitRevision = deletions.get(path);
                if (entry == null && current != null) {
                    reconcile(path, null, current, baseline, visible);
                } else if (explicitRevision != null && (entry == null || !entry.revision().equals(explicitRevision))) {
                    acknowledgement.accept(path);
                    if (entry == null) {
                        index.forget(path);
                    } else {
                        reconcile(path, entry, current, baseline, visible);
                    }
                } else if (entry != null && (!protectDeletes || explicitRevision != null)) {
                    requireLocal(path, null);
                    if (entry.directory() && changedDirectories.contains(path)) {
                        refresh();
                        Map<String, Entry> refreshed = index.remoteEntries();
                        Entry updated = refreshed.get(path);
                        if (updated == null || !entry.id().equals(updated.id()) || !updated.directory()
                                || refreshed.keySet().stream().anyMatch(child -> child.startsWith(path + "/"))) {
                            throw new IOException("NAS directory changed during deletion: " + path);
                        }
                        entry = updated;
                    }
                    remote.delete(path, entry.revision());
                    index.removeRemote(path);
                    changedDirectories.add(parent(path));
                    index.forget(path);
                    visible.remove(path);
                    activity.accept("delete", path);
                    if (explicitRevision != null) {
                        acknowledgement.accept(path);
                    }
                }
            } catch (RemoteFailure ex) {
                if (ex.status() != 409) {
                    throw ex;
                }
                failure = accumulate(failure, ex);
            } catch (IOException ex) {
                failure = accumulate(failure, ex);
            }
        }
        if (protectDeletes) {
            failure = accumulate(failure, new IOException("Drive paused bulk deletion because " + missing
                    + " tracked files are missing from the local folder"));
        }
        if (failure != null) {
            throw failure;
        }
        return Map.copyOf(visible);
    }

    synchronized boolean clean() throws IOException {
        Map<String, String> local = scanLocal();
        Map<String, Index.Baseline> baselines = index.baselines();
        Map<String, Entry> entries = index.remoteEntries();
        Set<String> blocked = blocked(entries, local);
        for (Map.Entry<String, String> item : local.entrySet()) {
            String path = item.getKey();
            if (filtered(path, blocked)) {
                continue;
            }
            Entry entry = entries.get(path);
            Index.Baseline baseline = baselines.get(path);
            if (entry == null || baseline == null || !item.getValue().equals(baseline.fingerprint())
                    || entry.directory() != DIRECTORY.equals(item.getValue())
                    || !entry.directory() && !baseline.revision().equals(entry.revision())) {
                return false;
            }
            requireLocal(path, item.getValue());
        }
        if (!folder.onDemand() && folder.mode() != Mode.DOWNLOAD) {
            for (String path : baselines.keySet()) {
                if (entries.containsKey(path) && !local.containsKey(path) && !filtered(path, blocked)) {
                    return false;
                }
            }
        }
        return true;
    }

    synchronized int freeSpace() throws IOException {
        if (!folder.onDemand() || folder.mode() == Mode.UPLOAD) {
            return 0;
        }
        Map<String, String> local = scanLocal();
        Map<String, Entry> entries = index.remoteEntries();
        Map<String, Index.Baseline> baselines = index.baselines();
        Set<String> blocked = blocked(entries, local);
        int removed = 0;
        for (Entry entry : entries.values()) {
            String path = entry.path();
            Index.Baseline baseline = baselines.get(path);
            if (entry.directory() || baseline == null || !entry.revision().equals(baseline.revision())
                    || !Objects.equals(local.get(path), baseline.fingerprint()) || filtered(path, blocked)
                    || busy.test(path) || conflictPath(path)) {
                continue;
            }
            Path target = requireLocal(path, baseline.fingerprint());
            index.forget(path);
            Files.delete(target);
            removed++;
        }
        return removed;
    }

    private Map<String, String> scanLocal() throws IOException {
        checkRoot();
        Map<String, LocalFiles.Fingerprint> previous = index.fingerprints();
        Map<String, LocalFiles.Fingerprint> scanned = new HashMap<>();
        Map<String, String> local = LocalFiles.scan(root, folder.excludes(), previous, scanned);
        checkRoot();
        index.fingerprints(previous, scanned);
        return local;
    }

    private static boolean conflictPath(String path) {
        for (String part : path.split("/")) {
            if (part.startsWith("Drive conflict ")) {
                return true;
            }
        }
        return false;
    }

    @FunctionalInterface
    interface DeleteAcknowledgement {
        void accept(String path) throws IOException;
    }

    private void refresh() throws IOException {
        String cursor = index.value("cursor");
        boolean reset = cursor.isEmpty();
        while (true) {
            Page page;
            try {
                page = remote.changes(cursor);
            } catch (RemoteFailure ex) {
                if (ex.status() != 410 || reset) {
                    throw ex;
                }
                cursor = "";
                reset = true;
                continue;
            }
            if (page.cursor().isEmpty() || (page.more() && page.cursor().equals(cursor))) {
                throw new IOException("Invalid Drive changes cursor");
            }
            index.savePage(page, reset);
            if (!page.more()) {
                return;
            }
            cursor = page.cursor();
            reset = false;
        }
    }

    private void reconcile(String path, Entry entry, String current, Index.Baseline baseline,
                           Map<String, Entry> visible) throws IOException {
        if (entry == null) {
            reconcileMissing(path, current, baseline, visible);
            return;
        }
        boolean canDownload = folder.mode() != Mode.UPLOAD;
        boolean canUpload = folder.mode() != Mode.DOWNLOAD;
        boolean remoteChanged = baseline == null || !entry.revision().equals(baseline.revision());
        boolean localChanged = baseline == null || !Objects.equals(current, baseline.fingerprint());
        if (entry.directory() && DIRECTORY.equals(current)) {
            if (remoteChanged || localChanged) {
                index.baseline(path, entry.revision(), DIRECTORY);
            }
            return;
        }
        if (current == null) {
            if (folder.onDemand() && !entry.directory() && baseline != null) {
                // A missing cache file cannot become an implicit delete after switching to full sync.
                index.forget(path);
            }
            if (canDownload && (entry.directory() || !folder.onDemand())) {
                pull(entry, null, false);
            }
            return;
        }
        if (!remoteChanged && !localChanged) {
            return;
        }
        boolean sameKind = entry.directory() == DIRECTORY.equals(current);
        if (canUpload && !remoteChanged && localChanged && sameKind) {
            publish(path, current, entry.revision(), visible);
        } else if (canDownload) {
            pull(entry, current, localChanged);
        } else if (localChanged) {
            throw new IOException("Conflicting local and NAS changes at " + path);
        }
    }

    private void reconcileRecreated(String path, Entry entry, String current, String deletedRevision,
                                    Map<String, Entry> visible) throws IOException {
        boolean sameKind = entry != null && entry.directory() == DIRECTORY.equals(current);
        if (folder.mode() != Mode.DOWNLOAD && sameKind && !entry.directory()
                && entry.revision().equals(deletedRevision)) {
            publish(path, current, entry.revision(), visible);
        } else {
            reconcile(path, entry, current, null, visible);
        }
    }

    private void reconcileMissing(String path, String current, Index.Baseline baseline,
                                  Map<String, Entry> visible) throws IOException {
        if (current == null) {
            index.forget(path);
            return;
        }
        if (baseline == null || folder.mode() == Mode.UPLOAD) {
            if (folder.mode() != Mode.DOWNLOAD) {
                publish(path, current, "", visible);
            }
            return;
        }
        Path target = requireLocal(path, current);
        if (busy.test(path)) {
            return;
        }
        if (current.equals(baseline.fingerprint())) {
            if (DIRECTORY.equals(current) && !emptyDirectory(target)) {
                return;
            }
            Path trash = root.resolve(".panasms-trash");
            if (Files.notExists(trash, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(trash);
            }
            if (!Files.isDirectory(trash, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Drive trash is unavailable");
            }
            Path recovery = Files.createDirectory(trash.resolve(UUID.randomUUID().toString()));
            Files.move(target, recovery.resolve(target.getFileName()));
            activity.accept("delete", path);
        } else {
            saveConflict(path, target);
        }
        index.forget(path);
    }

    private void publish(String path, String fingerprint, String revision, Map<String, Entry> visible)
            throws IOException {
        Path source = requireLocal(path, fingerprint);
        Entry result;
        if (DIRECTORY.equals(fingerprint)) {
            result = remote.mkdir(path);
            activity.accept("mkdir", path);
        } else {
            Path snapshot = Files.createTempFile(root, ".panasms-upload-", ".tmp");
            try {
                Files.copy(source, snapshot, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
                if (!Files.isRegularFile(snapshot, LinkOption.NOFOLLOW_LINKS)
                        || !fingerprint.equals(LocalFiles.digest(snapshot))) {
                    throw new IOException("Local file changed during upload preparation: " + path);
                }
                result = remote.upload(path, snapshot, revision);
                activity.accept("upload", path);
            } finally {
                Files.deleteIfExists(snapshot);
            }
        }
        index.putRemote(result);
        index.baseline(path, result.revision(), fingerprint);
        visible.put(path, result);
    }

    synchronized void fetch(Entry entry) throws IOException {
        checkRoot();
        if (folder.paused() || folder.mode() == Mode.UPLOAD || filtered(entry.path(), Set.of())
                || entry.deleted() || entry.directory()) {
            throw new IOException("Drive file is unavailable for download: " + entry.path());
        }
        Path target = LocalFiles.resolve(root, entry.path());
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            pull(entry, null, false);
        }
    }

    private void pull(Entry entry, String current, boolean conflict) throws IOException {
        String path = entry.path();
        Path target = requireLocal(path, current);
        if (entry.directory()) {
            if (current != null) {
                saveConflict(path, target);
            }
            Files.createDirectory(target);
            activity.accept("mkdir", path);
            index.baseline(path, entry.revision(), DIRECTORY);
            return;
        }
        Path temporary = Files.createTempFile(target.getParent(), ".panasms-download-", ".tmp");
        try {
            remote.download(entry, temporary);
            String fingerprint = LocalFiles.digest(temporary);
            requireLocal(path, current);
            if (current != null && busy.test(path)) {
                throw new IOException("Drive file is in use: " + path);
            }
            if (!fingerprint.equals(current)) {
                if (entry.modifiedNs() != 0) {
                    Files.setLastModifiedTime(temporary, FileTime.from(entry.modifiedNs(), TimeUnit.NANOSECONDS));
                }
                if (current != null && (conflict || DIRECTORY.equals(current))) {
                    if (DIRECTORY.equals(current) && !emptyDirectory(target)) {
                        throw new IOException("Cannot replace a nonempty local directory: " + path);
                    }
                    saveConflict(path, target);
                    current = null;
                }
                if (current == null) {
                    Files.move(temporary, target);
                } else {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                }
            }
            index.baseline(path, entry.revision(), fingerprint);
            activity.accept("download", path);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void saveConflict(String path, Path target) throws IOException {
        Files.move(target, target.resolveSibling("Drive conflict " + UUID.randomUUID()));
        activity.accept("conflict", path);
    }

    private Map<String, Entry> visible(Map<String, Entry> entries, Map<String, String> local) {
        Set<String> blocked = blocked(entries, local);
        Map<String, Entry> visible = new HashMap<>(entries);
        visible.keySet().removeIf(path -> filtered(path, blocked));
        return visible;
    }

    private boolean filtered(String path, Set<String> blocked) {
        if (!LocalFiles.valid(path) || LocalFiles.excluded(path, folder.excludes())) {
            return true;
        }
        for (String prefix = path; !prefix.isEmpty(); prefix = parent(prefix)) {
            if (blocked.contains(prefix)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> blocked(Map<String, Entry> entries, Map<String, String> local) {
        Set<String> blocked = new HashSet<>();
        Map<String, String> normalized = new HashMap<>();
        Set<String> paths = new HashSet<>(entries.keySet());
        paths.addAll(local.keySet());
        for (String path : paths) {
            if ("unsupported".equals(local.get(path))) {
                blocked.add(path);
            }
            for (String prefix = path; !prefix.isEmpty(); prefix = parent(prefix)) {
                String original = normalized.putIfAbsent(LocalFiles.key(prefix), prefix);
                if (original != null && !original.equals(prefix)) {
                    blocked.add(original);
                    blocked.add(prefix);
                }
            }
        }
        return blocked;
    }

    private Path requireLocal(String path, String expected) throws IOException {
        checkRoot();
        Path target = LocalFiles.resolve(root, path);
        String actual;
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            actual = LocalFiles.digest(target);
        } else if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            actual = DIRECTORY;
        } else {
            actual = Files.notExists(target, LinkOption.NOFOLLOW_LINKS) ? null : "unsupported";
        }
        if (!Objects.equals(expected, actual)) {
            throw new IOException("Local path changed during synchronization: " + path);
        }
        return target;
    }

    private void validateRoot() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Drive folder is unavailable: " + root);
        }
    }

    private String readRootMarker() throws IOException {
        Path file = root.resolve(ROOT_MARKER);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Drive folder marker is unavailable: " + root);
        }
        return Files.readString(file);
    }

    private void checkRoot() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Drive synchronization interrupted");
        }
        validateRoot();
        if (!rootId.equals(readRootMarker())) {
            throw new IOException("Drive folder changed: " + root);
        }
    }

    private static boolean emptyDirectory(Path path) throws IOException {
        try (var contents = Files.newDirectoryStream(path)) {
            return !contents.iterator().hasNext();
        }
    }

    private static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash == -1 ? "" : path.substring(0, slash);
    }

    private static int depth(String path) {
        return (int) path.chars().filter(character -> character == '/').count();
    }

    private static IOException accumulate(IOException current, IOException next) {
        if (current == null) {
            return next;
        }
        current.addSuppressed(next);
        return current;
    }

    @Override
    public synchronized void close() throws IOException {
        index.close();
    }
}
