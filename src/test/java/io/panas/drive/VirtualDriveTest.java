package io.panas.drive;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import jnr.constants.platform.OpenFlags;
import jnr.ffi.Memory;
import jnr.ffi.Pointer;
import jnr.ffi.Runtime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import ru.serce.jnrfuse.struct.FuseFileInfo;

class VirtualDriveTest {
    @TempDir
    Path root;

    @Test
    void deletionJournalKeepsTheObservedRevisionAcrossRestarts() throws IOException {
        Path mount = root.resolve("mount");
        Path cache = root.resolve("data");
        Entry entry = file("online.txt");
        try (VirtualDrive drive = new VirtualDrive(mount, cache, false, ignored -> {
            throw new IOException("Unexpected hydration");
        })) {
            drive.refresh(Map.of(entry.path(), entry));
            drive.mutate(entry.path(), false, () -> Files.deleteIfExists(cache.resolve(entry.path())));
            assertTrue(drive.hidden(entry.path()));
        }
        try (VirtualDrive recovered = new VirtualDrive(mount, cache, false, ignored -> {
            throw new IOException("Unexpected hydration");
        })) {
            assertEquals(Map.of(entry.path(), entry.revision()), recovered.deleted());
            recovered.acknowledgeDeleted(entry.path());
            assertFalse(recovered.hidden(entry.path()));
        }
    }

    @Test
    void refusesAnEscapingCatalogPath() throws IOException {
        Entry entry = file("../outside");
        try (VirtualDrive drive = new VirtualDrive(root.resolve("mount"), root.resolve("data"), false, ignored -> {
            throw new IOException("Unexpected hydration");
        })) {
            assertThrows(IOException.class, () -> drive.refresh(Map.of(entry.path(), entry)));
        }
    }

    @Test
    void excludesInternalFilesFromTheCatalogAndCache() throws IOException {
        Path cache = root.resolve("data");
        try (VirtualDrive drive = new VirtualDrive(root.resolve("mount"), cache, false, ignored -> {
            throw new IOException("Unexpected hydration");
        })) {
            Entry internal = file("sub/.git/config");
            Files.writeString(cache.resolve(".panasms-root"), "private");
            drive.refresh(Map.of(internal.path(), internal));
            assertTrue(drive.children("").isEmpty());
            assertThrows(IOException.class, () -> drive.local(internal.path()));
            assertThrows(IOException.class, () -> drive.local(".panasms-root"));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "panas.test.fuse", matches = "true")
    void nativeCallbacksReadAndWriteThroughOpenHandle() throws IOException {
        Path cache = root.resolve("data");
        Entry entry = file("online.txt");
        AtomicInteger downloads = new AtomicInteger();
        try (VirtualDrive drive = new VirtualDrive(root.resolve("mount"), cache, false, remote -> {
            downloads.incrementAndGet();
            Files.writeString(cache.resolve(remote.path()), "remote");
        })) {
            drive.refresh(Map.of(entry.path(), entry));
            MountFilesystem callbacks = new MountFilesystem(drive);
            Runtime runtime = Runtime.getSystemRuntime();
            FuseFileInfo info = FuseFileInfo.of(Memory.allocateDirect(runtime, 128, true));
            info.flags.set(OpenFlags.O_RDWR.intValue());
            Pointer buffer = Memory.allocateDirect(runtime, 16, true);
            assertEquals(0, callbacks.open("/online.txt", info));
            try {
                assertTrue(callbacks.busy("online.txt"));
                assertEquals(0, downloads.get());
                assertEquals(3, callbacks.read("/online.txt", buffer, 3, 1, info));
                assertEquals(1, downloads.get());
                byte[] slice = new byte[3];
                buffer.get(0, slice, 0, slice.length);
                assertArrayEquals("emo".getBytes(StandardCharsets.UTF_8), slice);
                byte[] replacement = "ABC".getBytes(StandardCharsets.UTF_8);
                buffer.put(0, replacement, 0, replacement.length);
                assertEquals(replacement.length, callbacks.write("/online.txt", buffer, replacement.length, 1, info));
            } finally {
                assertEquals(0, callbacks.release("/online.txt", info));
            }
            assertFalse(callbacks.busy("online.txt"));
            assertEquals("rABCte", Files.readString(cache.resolve("online.txt")));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "panas.test.fuse", matches = "true")
    void mountedFilesHydrateOnlyWhenOpened() throws IOException {
        Path mount = root.resolve("mount");
        Path cache = root.resolve("data");
        Entry entry = file("online.txt");
        Entry deleted = file("unhydrated.txt");
        AtomicInteger downloads = new AtomicInteger();
        try (VirtualDrive drive = new VirtualDrive(mount, cache, false, remote -> {
            downloads.incrementAndGet();
            Files.writeString(cache.resolve(remote.path()), "remote");
        })) {
            drive.refresh(Map.of(entry.path(), entry, deleted.path(), deleted));
            drive.start();
            assertEquals(6, Files.size(mount.resolve(entry.path())));
            try (var list = Files.list(mount)) {
                assertEquals(2, list.count());
            }
            assertEquals(0, downloads.get());
            assertEquals("remote", Files.readString(mount.resolve(entry.path())));
            assertEquals(1, downloads.get());
            Files.writeString(mount.resolve(entry.path()), "local");
            assertEquals("local", Files.readString(cache.resolve(entry.path())));
            Files.createDirectory(mount.resolve("sub"));
            Files.move(mount.resolve(entry.path()), mount.resolve("sub/renamed.txt"));
            assertEquals("local", Files.readString(cache.resolve("sub/renamed.txt")));
            Files.delete(mount.resolve(deleted.path()));
            assertFalse(Files.exists(mount.resolve(deleted.path())));
            assertEquals(Map.of(entry.path(), entry.revision(), deleted.path(), deleted.revision()), drive.deleted());
            assertEquals(1, downloads.get());
            Files.writeString(mount.resolve(deleted.path()), "recreated");
            assertEquals("recreated", Files.readString(mount.resolve(deleted.path())));
            drive.acknowledgeDeleted(deleted.path());
            assertEquals("recreated", Files.readString(cache.resolve(deleted.path())));
        }
    }

    private Entry file(String path) {
        return new Entry(path, "id", "rev", 6, 123, false, false);
    }
}
