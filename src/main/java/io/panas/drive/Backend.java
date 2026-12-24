package io.panas.drive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.prefs.Preferences;

final class Backend implements AutoCloseable {
    private final Map<String, Pairing> pairs = new ConcurrentHashMap<>();
    private final Map<String, FolderSession> sessions = new ConcurrentHashMap<>();
    private final Deque<Activity> log = new ArrayDeque<>();
    private final Settings settings;
    private final Secrets secrets;
    private final Runnable exit;
    private final Preferences preferences = Preferences.userNodeForPackage(Backend.class);
    private final Object edits = new Object();
    private boolean closed;

    Backend(Path home, Secrets secrets, Runnable exit) throws IOException {
        this.secrets = secrets;
        this.exit = exit;
        settings = new Settings(home);
        for (Pairing pair : settings.load()) {
            install(pair, session(pair));
        }
    }

    private FolderSession session(Pairing pair) {
        return new FolderSession(pair, settings.state(pair.folder().id()), secrets, this::event);
    }

    private void install(Pairing pair, FolderSession session) {
        sessions.put(pair.folder().id(), session);
        pairs.put(pair.folder().id(), pair);
        session.start();
    }

    List<Folder> folders() {
        return pairs.values().stream().map(Pairing::folder)
                .sorted(Comparator.comparing(Folder::name).thenComparing(Folder::id)).toList();
    }

    Status status(String id) {
        FolderSession session = sessions.get(id);
        return session == null ? new Status("missing", "", false, 0, 0, null) : session.status();
    }

    private synchronized void event(Activity item) {
        log.addFirst(item);
        if (log.size() > 300) {
            log.removeLast();
        }
    }

    synchronized List<Activity> activity() {
        return List.copyOf(log);
    }

    void sync(String id) {
        FolderSession session = sessions.get(id);
        if (session != null) {
            session.request();
        }
    }

    private FolderSession require(String id) throws IOException {
        FolderSession session = sessions.get(id);
        if (session == null || closed) {
            throw new IOException("missing");
        }
        return session;
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    void save(Folder folder, String token) throws IOException {
        synchronized (edits) {
            if (closed) {
                throw new IOException("busy");
            }
            Pairing old = pairs.get(folder.id());
            if (old != null && (!token.isBlank() || !folder.address().equals(old.folder().address()))) {
                throw new IOException("token");
            }
            Pairing next = settings.prepare(folder, old, old == null ? hash(token) : old.grantHash(),
                    List.copyOf(pairs.values()));
            if (old == null) {
                connect(next, token);
            } else {
                change(old, next);
            }
        }
    }

    private void connect(Pairing pair, String token) throws IOException {
        Folder folder = pair.folder();
        if (Files.exists(settings.state(folder.id()))) {
            throw new IOException("overlap");
        }
        DriveApi probe = new DriveApi(folder.address(), token, 0, (path, done, size) -> { });
        probe.changes("");
        try {
            secrets.put(folder.id(), token);
        } catch (IOException | RuntimeException | LinkageError ex) {
            throw new IOException("secret", ex);
        }
        FolderSession session = session(pair);
        try {
            session.prepareMount();
            settings.save(pair);
        } catch (IOException | RuntimeException failure) {
            try {
                session.close();
            } finally {
                secrets.remove(folder.id());
            }
            throw failure;
        }
        install(pair, session);
    }

    private void change(Pairing old, Pairing next) throws IOException {
        FolderSession previous = require(old.folder().id());
        boolean changingLocation = !old.folder().local().equals(next.folder().local())
                || old.folder().onDemand() != next.folder().onDemand();
        synchronized (previous) {
            previous.checkUnused();
            if (changingLocation) {
                previous.verifyTransition();
            }
            previous.close();
        }
        FolderSession replacement = session(next);
        try {
            settings.move(old, next);
            if (next.folder().onDemand() && !old.folder().onDemand()
                    && !old.root().equals(next.folder().local())) {
                Files.createDirectory(old.root());
            }
            replacement.prepareMount();
            settings.save(next);
        } catch (IOException | RuntimeException failure) {
            replacement.close();
            settings.recover(old);
            install(old, session(old));
            throw failure;
        }
        install(next, replacement);
        settings.recover(next);
    }

    void pause(String id, boolean paused) throws IOException {
        synchronized (edits) {
            FolderSession session = require(id);
            if (paused) {
                session.interrupt();
            }
            Pairing old = pairs.get(id);
            change(old, new Pairing(old.folder().paused(paused), old.storage(), old.grantHash()));
        }
    }

    void remove(String id) throws IOException {
        synchronized (edits) {
            FolderSession current = require(id);
            current.checkUnused();
            current.close();
            Pairing pair = pairs.get(id);
            try {
                settings.remove(pair);
            } catch (IOException ex) {
                install(pair, session(pair));
                throw ex;
            }
            sessions.remove(id);
            pairs.remove(id);
            try {
                secrets.remove(id);
            } catch (IOException | RuntimeException ex) {
                settings.save(pair);
                install(pair, session(pair));
                throw new IOException("secret", ex);
            }
        }
    }

    int freeSpace(String id) throws IOException {
        return require(id).freeSpace();
    }

    List<Version> versions(String id, String path) throws IOException {
        return require(id).versions(path);
    }

    void restore(String id, String path, String version) throws IOException {
        require(id).restore(path, version);
    }

    boolean autostart() {
        return Startup.enabled();
    }

    void autostart(boolean value) throws IOException {
        Startup.configure(value);
    }

    boolean dark() {
        return preferences.getBoolean("dark", false);
    }

    String language() {
        String system = Locale.getDefault().getLanguage();
        return preferences.get("language", List.of("uk", "ru").contains(system) ? system : "en");
    }

    void appearance(String language, boolean dark) {
        preferences.put("language", language);
        preferences.putBoolean("dark", dark);
    }

    boolean autoUpdate() {
        return preferences.getBoolean("checkUpdates", true);
    }

    void autoUpdate(boolean value) {
        preferences.putBoolean("checkUpdates", value);
    }

    String checkUpdate() throws IOException {
        return Updates.check();
    }

    void quit() {
        exit.run();
    }

    @Override
    public void close() throws IOException {
        synchronized (edits) {
            closed = true;
            sessions.values().forEach(FolderSession::interrupt);
            IOException failed = null;
            for (FolderSession session : sessions.values()) {
                try {
                    session.close();
                } catch (IOException ex) {
                    failed = ex;
                }
            }
            if (failed != null) {
                throw failed;
            }
        }
    }
}
