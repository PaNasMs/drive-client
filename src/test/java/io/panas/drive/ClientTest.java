package io.panas.drive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class ClientTest {
    private static final String TOKEN = "f".repeat(64);
    private final String id = UUID.randomUUID().toString();
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger deletes = new AtomicInteger();
    private final TestSecrets secrets = new TestSecrets();
    private volatile boolean offline;
    private volatile boolean badDigest;
    @TempDir Path temp;
    private Path local;
    private Path home;
    private HttpServer server;
    private String address;

    static final class TestSecrets implements Secrets {
        private final Map<String, String> tokens = new ConcurrentHashMap<>();
        public String get(String key) { return tokens.get(key); }
        public void put(String key, String value) { tokens.put(key, value); }
        public void remove(String key) { tokens.remove(key); }
    }

    @BeforeEach
    void start() throws IOException {
        home = temp.resolve("state").toAbsolutePath();
        local = Files.createDirectory(temp.resolve("Documents")).toRealPath();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        address = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v1/drive/sync", this::reply);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void reply(HttpExchange exchange) throws IOException {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            if (!("Bearer " + TOKEN).equals(headers.getFirst("Authorization"))
                    || !"1".equals(headers.getFirst("X-PaNasMs-Request"))
                    || !address.equals(headers.getFirst("Origin"))) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            if (offline) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            JsonNode op = json.readTree(exchange.getRequestBody());
            byte[] data = new byte[] {1, 2, 3};
            Entry entry = new Entry("photo.jpg", "1", "r1", data.length, 1000000000L, false, false);
            Object result;
            switch (op.path("op").asText()) {
                case "changes" -> result = Map.of("cursor", "v:1", "changes",
                        op.path("cursor").asText().isEmpty() ? List.of(entry) : List.of());
                case "read" -> {
                    reads.incrementAndGet();
                    result = Map.of("done", true, "data", data, "offset", data.length,
                            "sha256", badDigest ? "corrupt" : digest(data));
                }
                case "delete" -> {
                    deletes.incrementAndGet();
                    result = Map.of("done", true);
                }
                default -> {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
            }
            byte[] bytes = json.writeValueAsBytes(result);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String digest(byte[] data) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
    }

    private Folder folder(boolean demand) {
        return new Folder(id, "Documents", address, local, demand, Mode.BOTH, List.of("build"), 0, false);
    }

    private Backend backend() throws IOException {
        return new Backend(home, secrets, () -> { });
    }

    static void await(Backend backend, String id) throws InterruptedException {
        Instant end = Instant.now().plusSeconds(20);
        while (Instant.now().isBefore(end)) {
            Status status = backend.status(id);
            if ("idle".equals(status.key()) && status.lastSync() != null) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError(backend.status(id));
    }

    @Test
    void privateTransportAndInvalidResponses() throws IOException {
        for (String invalid : List.of("http://8.8.8.8", "http://example:token@127.0.0.1", "http://127.0.0.1/?q",
                "https://example.net/unrelated", "file:///tmp", "http://[2001:db8::1]")) {
            assertThrows(IOException.class, () -> DriveApi.origin(invalid));
        }
        assertEquals(address, DriveApi.origin(address + "/api/v1/drive/sync"));
        assertEquals("https://nas.example.net", DriveApi.origin("https://nas.example.net/"));
        DriveApi api = new DriveApi(address, TOKEN, 0, (path, done, size) -> { });
        Entry entry = api.changes("").changes().getFirst();
        badDigest = true;
        assertThrows(IOException.class, () -> api.download(entry, temp.resolve("bad")));
        assertEquals(403, assertThrows(RemoteFailure.class, () -> new DriveApi(address,
                "a".repeat(64), 0, (path, done, size) -> { }).changes("")).status());
        assertTrue(Updates.compare("0.10.2", "0.9.9") > 0);
    }

    @Test
    @EnabledIfSystemProperty(named = "panas.test.secrets", matches = "true")
    void roundTripInSystemStore() throws IOException {
        Secrets store = Secrets.system(temp);
        store.put(id, TOKEN);
        try {
            assertEquals(TOKEN, Secrets.system(temp).get(id));
        } finally {
            store.remove(id);
        }
        assertThrows(IOException.class, () -> store.get(id));
    }

    @Test
    void refusesWholeVolumeAndNestedFolders() throws IOException {
        Settings settings = new Settings(home);
        Path volume = local.getRoot();
        Folder whole = new Folder(id, "Disk", address, volume, false, Mode.BOTH, List.of(), 0, false);
        assertThrows(IOException.class, () -> settings.prepare(whole, null, "token", List.of()));
        Pairing first = settings.prepare(folder(false), null, "token", List.of());
        Path sub = Files.createDirectory(local.resolve("Sub"));
        Folder nested = new Folder(UUID.randomUUID().toString(), "Sub", address, sub, true,
                Mode.BOTH, List.of(), 0, false);
        assertThrows(IOException.class, () -> settings.prepare(nested, null, "other", List.of(first)));
    }

    @Test
    void fullCopyRestartAndOfflineSwitch() throws Exception {
        try (Backend backend = backend()) {
            backend.save(folder(false), TOKEN);
            await(backend, id);
            assertFalse(Files.readString(home.resolve(id).resolve("connection.json")).contains(TOKEN));
            assertEquals(3, Files.size(local.resolve("photo.jpg")));
            offline = true;
            assertThrows(IOException.class, () -> backend.save(folder(true), ""));
            assertFalse(backend.folders().getFirst().onDemand());
            assertEquals(3, Files.size(local.resolve("photo.jpg")));
            backend.pause(id, true);
        }
        try (Backend backend = backend()) {
            assertTrue(backend.folders().getFirst().paused());
            offline = false;
            backend.pause(id, false);
            await(backend, id);
            backend.remove(id);
            assertTrue(secrets.tokens.isEmpty());
            assertTrue(Files.exists(local.resolve("photo.jpg")));
            assertEquals(1, reads.get());
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "panas.test.winfsp", matches = "true")
    void windowsMount() throws Exception {
        Path letter = List.of("X:", "Y:", "Z:", "W:").stream().map(value -> Path.of(value + "\\"))
                .filter(Files::notExists).findFirst().orElseThrow();
        Folder virtual = new Folder(id, "Documents", address, letter, true, Mode.BOTH, List.of(), 0, false);
        try (Backend backend = backend()) {
            backend.save(folder(false), TOKEN);
            await(backend, id);
            backend.save(virtual, "");
            await(backend, id);
            assertEquals(3, Files.readAllBytes(letter.resolve("photo.jpg")).length);
            assertEquals(1, backend.freeSpace(id));
            assertEquals(3, Files.size(letter.resolve("photo.jpg")));
            assertEquals(1, reads.get());
            assertEquals(3, Files.readAllBytes(letter.resolve("photo.jpg")).length);
            assertEquals(2, reads.get());
            backend.save(folder(false), "");
            await(backend, id);
            assertTrue(Files.exists(local.resolve("photo.jpg")));
            assertEquals(0, deletes.get());
        }
    }

    @Test
    void incompleteTransitionRollsBackOnRestart() throws Exception {
        try (Backend backend = backend()) {
            backend.save(folder(false), TOKEN);
            await(backend, id);
        }
        Settings settings = new Settings(home);
        Pairing original = settings.load().getFirst();
        Pairing moved = new Pairing(folder(true), temp.resolve("alternate").toString(), original.grantHash());
        settings.move(original, moved);
        assertFalse(Files.exists(local));
        assertEquals(original, settings.load().getFirst());
        assertEquals(3, Files.size(local.resolve("photo.jpg")));
    }

    @Test
    @EnabledIfSystemProperty(named = "panas.test.fuse", matches = "true")
    void switchModesWithRealMountAndRestart() throws Exception {
        try (Backend backend = backend()) {
            backend.save(folder(false), TOKEN);
            await(backend, id);
            backend.save(folder(true), "");
            await(backend, id);
            assertEquals(3, Files.readAllBytes(local.resolve("photo.jpg")).length);
            assertEquals(1, reads.get());
            assertEquals(1, backend.freeSpace(id));
            assertEquals(3, Files.size(local.resolve("photo.jpg")));
            assertEquals(1, reads.get());
        }
        try (Backend backend = backend()) {
            await(backend, id);
            assertEquals(1, reads.get());
            assertEquals(3, Files.readAllBytes(local.resolve("photo.jpg")).length);
            assertEquals(2, reads.get());
            assertEquals(1, backend.freeSpace(id));
            backend.save(folder(false), "");
            await(backend, id);
            assertEquals(3, Files.size(local.resolve("photo.jpg")));
            assertEquals(3, reads.get());
            assertEquals(0, deletes.get());
            Files.writeString(local.resolve("photo.jpg"), "modified", StandardOpenOption.TRUNCATE_EXISTING);
            assertThrows(IOException.class, () -> backend.save(folder(true), ""));
            assertEquals("modified", Files.readString(local.resolve("photo.jpg")));
        }
    }
}
