package io.panas.drive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SyncEngineTest {
    @TempDir
    Path temporary;
    private final Server server = new Server();

    @Test
    void preservesBothConcurrentEditsAndRestartsFromCursor() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        server.put("report.txt", "original");
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
        }
        Files.writeString(root.resolve("report.txt"), "offline");
        server.put("report.txt", "server");
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
            assertEquals("server", Files.readString(root.resolve("report.txt")));
            try (var files = Files.newDirectoryStream(root, "Drive conflict *")) {
                assertEquals("offline", Files.readString(files.iterator().next()));
            }
            assertTrue(server.readExistingCursor);
        }
    }

    @Test
    void onDemandHydratesOnlyOnAccessAndRejectsAnOutdatedDeletion() throws IOException {
        Path root = temporary.resolve("cache");
        Entry original = server.put("online.txt", "original");
        server.put("another.txt", "second");
        try (SyncEngine engine = engine(root, true)) {
            assertEquals(2, engine.sync().size());
            assertEquals(0, server.downloads);
            engine.fetch(original);
            assertEquals("original", Files.readString(root.resolve("online.txt")));
            Files.delete(root.resolve("online.txt"));
            Entry newer = server.put("online.txt", "updated");
            List<String> acknowledged = new ArrayList<>();
            assertEquals(newer, engine.sync(Map.of("online.txt", original.revision()), acknowledged::add)
                    .get("online.txt"));
            assertEquals(List.of("online.txt"), acknowledged);
            assertEquals(0, server.deletes);
            assertFalse(Files.exists(root.resolve("another.txt")));
            engine.sync(Map.of("another.txt", server.live.get("another.txt").revision()), acknowledged::add);
            assertEquals(1, server.deletes);
            assertEquals(1, server.downloads);
        }
    }

    @Test
    void refusesDeletesWhenRootHasBeenReplacedAndBlocksBulkLoss() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        for (int i = 0; i < 6; i++) {
            server.put("file-" + i, "contents");
        }
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
            for (int i = 0; i < 6; i++) {
                Files.delete(root.resolve("file-" + i));
            }
            assertThrows(IOException.class, engine::sync);
            assertEquals(0, server.deletes);
            Files.move(root, temporary.resolve("disconnected"));
            Files.createDirectory(root);
            assertThrows(IOException.class, engine::sync);
            assertEquals(0, server.deletes);
        }
    }

    @Test
    void resetsCursorAndMovesDeletedFileToRecoveryDirectory() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        Entry original = server.put("report.txt", "recoverable");
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
            server.delete("report.txt", original.revision());
            server.reset = true;
            engine.sync();
            assertFalse(Files.exists(root.resolve("report.txt")));
            try (var files = Files.walk(root.resolve(".panasms-trash"))) {
                Path recovery = files.filter(path -> path.getFileName().toString().equals("report.txt"))
                        .findFirst().orElseThrow();
                assertEquals("recoverable", Files.readString(recovery));
            }
        }
    }

    @Test
    void ignoresCaseCollisionsReservedNamesAndExcludedSubtrees() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        server.put("Foo", "first");
        server.put("foo", "second");
        server.put("COM1.txt", "unsafe");
        server.put("../escape", "unsafe");
        server.put(".git/config", "private");
        server.put("excluded/doc.txt", "excluded");
        server.put("allowed", "included");
        try (SyncEngine engine = engine(root, false)) {
            assertEquals(List.of("allowed"), List.copyOf(engine.sync().keySet()));
            assertEquals(1, server.downloads);
        }
    }

    @Test
    void freesOnlyCleanHydratedBytesAndDoesNotInterpretEvictionAsDeletion() throws IOException {
        Path root = temporary.resolve("cache");
        Entry clean = server.put("clean.txt", "clean");
        Entry modified = server.put("modified.txt", "original");
        Entry busy = server.put("busy.txt", "in use");
        server.put("Drive conflict report", "copy");
        try (SyncEngine engine = engine(root, true)) {
            Map<String, Entry> entries = engine.sync();
            for (Entry entry : entries.values()) {
                engine.fetch(entry);
            }
            assertTrue(engine.clean());
            engine.setBusy(path -> path.equals(busy.path()));
            Files.writeString(root.resolve(modified.path()), "local edit");
            Files.writeString(root.resolve("new.txt"), "untracked");
            assertFalse(engine.clean());
            assertEquals(1, engine.freeSpace());
            assertFalse(Files.exists(root.resolve(clean.path())));
            assertEquals("local edit", Files.readString(root.resolve(modified.path())));
            assertTrue(Files.exists(root.resolve(busy.path())));
            assertTrue(Files.exists(root.resolve("new.txt")));
            assertTrue(Files.exists(root.resolve("Drive conflict report")));
            engine.sync();
            assertTrue(engine.clean());
            assertEquals(0, server.deletes);
            engine.fetch(clean);
            assertEquals("clean", Files.readString(root.resolve(clean.path())));
        }
    }

    @Test
    void recreatingATombstonedFilePreservesTheNewLocalContents() throws IOException {
        Path root = temporary.resolve("cache");
        Entry original = server.put("document", "old");
        try (SyncEngine engine = engine(root, true)) {
            engine.sync();
            Files.writeString(root.resolve("document"), "recreated");
            List<String> acknowledged = new ArrayList<>();
            engine.sync(Map.of("document", original.revision()), acknowledged::add);
            assertEquals(List.of("document"), acknowledged);
            assertEquals("recreated", server.contents.get("document"));
            assertEquals(0, server.deletes);
        }
    }

    @Test
    void restoresNewServerRevisionAfterRacingLocalDelete() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        server.put("report.txt", "original");
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
            Files.delete(root.resolve("report.txt"));
            server.changeDuringDelete = true;
            assertThrows(RemoteFailure.class, engine::sync);
            engine.sync();
            assertEquals("new revision", Files.readString(root.resolve("report.txt")));
            assertEquals(0, server.deletes);
        }
    }

    @Test
    void interruptedSyncLeavesServerFilesIntact() throws IOException {
        Path root = Files.createDirectory(temporary.resolve("files"));
        server.put("report.txt", "original");
        try (SyncEngine engine = engine(root, false)) {
            engine.sync();
            Files.delete(root.resolve("report.txt"));
            Thread.currentThread().interrupt();
            try {
                assertThrows(java.io.InterruptedIOException.class, engine::sync);
                assertEquals(0, server.deletes);
            } finally {
                Thread.interrupted();
            }
        }
    }

    private SyncEngine engine(Path root, boolean onDemand) throws IOException {
        Folder folder = new Folder("id", "name", "address", root, onDemand, Mode.BOTH,
                List.of("excluded"), 0, false);
        return new SyncEngine(folder, root, temporary.resolve("state"), server);
    }

    private static final class Server implements Remote {
        final Map<String, Entry> live = new HashMap<>();
        final Map<String, String> contents = new HashMap<>();
        final List<Entry> journal = new ArrayList<>();
        boolean reset;
        boolean changeDuringDelete;
        boolean readExistingCursor;
        int downloads;
        int deletes;

        Entry put(String path, String content) {
            Entry entry = new Entry(path, path, Integer.toString(journal.size() + 1), content.length(), 0, false, false);
            live.put(path, entry);
            contents.put(path, content);
            journal.add(entry);
            return entry;
        }

        @Override
        public Page changes(String cursor) throws IOException {
            if (cursor.isEmpty()) {
                return new Page(List.copyOf(live.values()), cursor(), false);
            }
            readExistingCursor = true;
            if (reset) {
                reset = false;
                throw new RemoteFailure(410);
            }
            return new Page(List.copyOf(journal.subList(Integer.parseInt(cursor) - 1, journal.size())), cursor(), false);
        }

        private String cursor() {
            return Integer.toString(journal.size() + 1);
        }

        @Override
        public void download(Entry entry, Path target) throws IOException {
            verify(entry.path(), entry.revision());
            downloads++;
            Files.writeString(target, contents.get(entry.path()));
        }

        @Override
        public Entry upload(String path, Path source, String revision) throws IOException {
            verify(path, revision);
            return put(path, Files.readString(source));
        }

        @Override
        public Entry mkdir(String path) {
            Entry entry = new Entry(path, path, Integer.toString(journal.size() + 1), 0, 0, true, false);
            live.put(path, entry);
            journal.add(entry);
            return entry;
        }

        @Override
        public void delete(String path, String revision) throws IOException {
            if (changeDuringDelete) {
                changeDuringDelete = false;
                put(path, "new revision");
            }
            verify(path, revision);
            Entry removed = live.remove(path);
            journal.add(new Entry(path, removed.id(), revision, 0, 0, removed.directory(), true));
            deletes++;
        }

        private void verify(String path, String revision) throws IOException {
            Entry previous = live.get(path);
            if (!Objects.equals(revision, previous == null ? "" : previous.revision())) {
                throw new RemoteFailure(409);
            }
        }
    }
}
