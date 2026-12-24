package io.panas.drive;

import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class FolderSession implements AutoCloseable {
    private final Pairing pair;
    private final Path state;
    private final Secrets secrets;
    private final Consumer<Activity> events;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("drive-sync").factory());
    private volatile Status status;
    private volatile long next;
    private volatile boolean closed;
    private volatile Thread active;
    private volatile boolean halted;
    private volatile int errors;
    private DriveApi api;
    private VirtualDrive mount;
    private SyncEngine engine;
    private FolderWatch watcher;
    private String viewedPath;
    private String viewedRevision;

    FolderSession(Pairing pair, Path state, Secrets secrets, Consumer<Activity> events) {
        this.pair = pair;
        this.state = state;
        this.secrets = secrets;
        this.events = events;
        status = new Status(folder().paused() ? "paused" : "idle", "", false, 0, 0, null);
    }

    Folder folder() {
        return pair.folder();
    }

    Status status() {
        return status;
    }

    void start() {
        if (!folder().paused()) {
            scheduler.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
        }
    }

    void request() {
        halted = false;
        next = 0;
    }

    private void dirty() {
        if (!halted && errors == 0) {
            next = Math.min(next, System.nanoTime() + TimeUnit.SECONDS.toNanos(3));
        }
    }

    private synchronized void tick() {
        if (closed || halted || next != 0 && System.nanoTime() - next < 0) {
            return;
        }
        active = Thread.currentThread();
        try {
            next = Long.MAX_VALUE;
            cycle();
            next = Math.min(next, System.nanoTime() + TimeUnit.SECONDS.toNanos(90));
            errors = 0;
        } catch (IOException | RuntimeException | LinkageError failure) {
            String key = reason(failure);
            if (errors == 0 || !status.key().equals(key)) {
                event(key, status.detail());
            }
            status = new Status(key, status.detail(), false, 0, 0, status.lastSync());
            halted = List.of("access", "unsafe", "storage", "driver", "secret", "invalid", "address").contains(key);
            next = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.min(600L, 5L << Math.min(errors++, 7)));
        } finally {
            active = null;
        }
    }

    static String reason(Throwable failure) {
        if (failure instanceof SocketException || failure instanceof UnknownHostException
                || failure instanceof HttpTimeoutException || failure instanceof javax.net.ssl.SSLException) {
            return "offline";
        }
        if (failure instanceof FileSystemException) {
            return "storage";
        }
        String message = String.valueOf(failure.getMessage());
        if (message.startsWith("Drive folder") || message.contains("bulk deletion")) {
            return "unsafe";
        }
        return message.matches("access|secret|busy|offline|conflict|unsafe|storage|driver|invalid|missing|address|token")
                ? message : "failed";
    }

    private DriveApi api() throws IOException {
        if (api == null) {
            String token;
            try {
                token = secrets.get(folder().id());
            } catch (IOException | RuntimeException | LinkageError ex) {
                throw new IOException("secret", ex);
            }
            api = new DriveApi(folder().address(), token, folder().limitKiB(), this::progress);
        }
        return api;
    }

    synchronized void prepareMount() throws IOException {
        if (folder().onDemand() && !folder().paused()) {
            open();
        }
    }

    private void open() throws IOException {
        if (engine == null) {
            engine = new SyncEngine(folder(), pair.root(), state, api());
            engine.setActivity(this::event);
            try {
                watcher = new FolderWatch(pair.root(), folder().excludes(), this::dirty);
            } catch (IOException | UnsupportedOperationException ex) {
                event("failed", "");
            }
        }
        if (folder().onDemand() && mount == null) {
            try {
                VirtualDrive drive = new VirtualDrive(folder().local(), pair.root(), folder().mode() == Mode.DOWNLOAD,
                        this::hydrate, state.resolve("deletions"));
                drive.refresh(engine.cachedEntries());
                drive.start();
                mount = drive;
                engine.setBusy(drive::busy);
            } catch (IOException | RuntimeException | LinkageError ex) {
                throw new IOException("driver", ex);
            }
        }
    }

    private void hydrate(Entry entry) throws IOException {
        Status before = status;
        try {
            engine.fetch(entry);
        } catch (IOException ex) {
            event(reason(ex), entry.path());
            throw ex;
        } finally {
            if (!before.busy() && active == null) {
                status = before;
            }
        }
    }

    private void event(String key, String path) {
        events.accept(new Activity(Instant.now(), folder().id(), key, path));
    }

    private void progress(String path, long offset, long total) {
        status = new Status("syncing", path, true, offset, total, status.lastSync());
    }

    private void cycle() throws IOException {
        progress("", 0, 0);
        open();
        if (mount == null) {
            engine.sync();
        } else {
            List<String> acknowledged = new ArrayList<>();
            Map<String, Entry> entries;
            try {
                entries = engine.sync(mount.deleted(), acknowledged::add);
            } finally {
                for (String path : acknowledged) {
                    mount.acknowledgeDeleted(path);
                }
            }
            mount.refresh(entries);
        }
        status = new Status("idle", "", false, 0, 0, Instant.now());
    }

    synchronized List<Version> versions(String path) throws IOException {
        if (closed || engine == null || !LocalFiles.valid(path) || LocalFiles.excluded(path, folder().excludes())) {
            throw new IOException("invalid");
        }
        Entry entry = engine.cachedEntries().get(path);
        List<Version> versions = api().versions(path);
        viewedPath = path;
        viewedRevision = entry == null ? "" : entry.revision();
        return versions;
    }

    synchronized void restore(String path, String version) throws IOException {
        if (closed || !path.equals(viewedPath) || folder().mode() == Mode.UPLOAD) {
            throw new IOException("invalid");
        }
        api().restore(path, version, viewedRevision);
        viewedPath = null;
        event("restore", path);
        request();
    }

    synchronized void verifyTransition() throws IOException {
        checkUnused();
        if (closed || folder().paused()) {
            throw new IOException("syncFirst");
        }
        try {
            cycle();
            if (!engine.clean() || mount != null && (!mount.deleted().isEmpty() || mount.busy(""))) {
                throw new IOException("syncFirst");
            }
        } catch (IOException ex) {
            status = new Status(reason(ex), "", false, 0, 0, status.lastSync());
            throw new IOException("syncFirst", ex);
        }
    }

    synchronized int freeSpace() throws IOException {
        if (!folder().onDemand()) {
            throw new IOException("invalid");
        }
        checkUnused();
        if (closed || folder().paused()) {
            throw new IOException("syncFirst");
        }
        try {
            cycle();
        } catch (IOException failure) {
            status = new Status(reason(failure), "", false, 0, 0, status.lastSync());
            throw failure;
        }
        // Keep the virtual drive mounted while excluding concurrent opens.
        synchronized (mount) {
            checkUnused();
            return engine.freeSpace();
        }
    }

    synchronized void checkUnused() throws IOException {
        // FUSE release may arrive just after the caller has closed the file.
        for (int attempt = 0; mount != null && mount.busy(""); attempt++) {
            if (attempt == 20) {
                throw new IOException("busy");
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("busy", ex);
            }
        }
    }

    void interrupt() {
        Thread runner = active;
        if (runner != null) {
            runner.interrupt();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (mount != null) {
            mount.close();
            mount = null;
        }
        closed = true;
        scheduler.shutdownNow();
        if (watcher != null) {
            watcher.close();
        }
        if (engine != null) {
            engine.close();
        }
    }
}
