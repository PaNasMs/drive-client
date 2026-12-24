package io.panas.drive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

final class DriveApi implements Remote {
    interface Progress {
        void report(String path, long offset, long total);
    }

    private static final String ROUTE = "/api/v1/drive/sync";
    private static final int CHUNK = 4 << 20;
    private static final int MAX_RESPONSE = 12 << 20;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12)).version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String origin;
    private final String token;
    private final long rate;
    private final Progress progress;

    DriveApi(String address, String token, int limitKiB, Progress progress) throws IOException {
        origin = origin(address);
        if (!token.matches("[a-f0-9]{64}")) {
            throw new IOException("token");
        }
        this.token = token;
        this.progress = progress;
        rate = limitKiB * 1024L;
    }

    static String origin(String address) throws IOException {
        try {
            URI uri = URI.create(address.strip());
            if (!List.of("http", "https").contains(Objects.toString(uri.getScheme(), ""))
                    || uri.getRawUserInfo() != null || uri.getHost() == null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() > 65535 || uri.getPort() == 0
                    || !List.of("", "/", ROUTE, ROUTE + "/").contains(uri.getRawPath())) {
                throw new IOException("address");
            }
            if ("https".equals(uri.getScheme())) {
                return "https://" + uri.getRawAuthority();
            }
            // Pin a private address for cleartext requests. A second DNS lookup could redirect the grant.
            InetAddress host = InetAddress.getByName(uri.getHost());
            boolean ula = host instanceof Inet6Address && (host.getAddress()[0] & 0xfe) == 0xfc;
            if (!(host.isLoopbackAddress() || host.isSiteLocalAddress() && !(host instanceof Inet6Address) || ula)) {
                throw new IOException("address");
            }
            String ip = host instanceof Inet6Address ? "[" + host.getHostAddress() + "]" : host.getHostAddress();
            return "http://" + ip + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
        } catch (IllegalArgumentException ex) {
            throw new IOException("address", ex);
        }
    }

    private ObjectNode op(String key, String path) {
        return JSON.createObjectNode().put("op", key).put("path", path);
    }

    private JsonNode post(ObjectNode body) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(origin + ROUTE))
                .header("Content-Type", "application/json").header("Origin", origin)
                .header("X-PaNasMs-Request", "1").header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(135)).POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)))
                .build();
        try {
            HttpResponse<byte[]> response = CLIENT.send(request,
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE));
            if (response.statusCode() != 200) {
                throw new RemoteFailure(response.statusCode());
            }
            JsonNode result = JSON.readTree(response.body());
            require(result.isObject());
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException("invalid");
        }
    }

    private static Entry entry(JsonNode result) throws IOException {
        require(result.isObject() && result.path("path").isTextual() && result.path("revision").isTextual()
                && result.path("size").canConvertToLong() && result.path("directory").isBoolean());
        Entry entry = JSON.treeToValue(result, Entry.class);
        require(!entry.revision().isEmpty() && entry.size() >= 0);
        return entry;
    }

    @Override
    public Page changes(String cursor) throws IOException {
        JsonNode result = post(op("changes", "").put("cursor", cursor));
        String next = result.path("cursor").asText("");
        boolean more = result.path("more").asBoolean();
        require(!next.isEmpty() && (!more || !next.equals(cursor))
                && (!result.has("changes") || result.get("changes").isArray()));
        List<Entry> changes = new ArrayList<>();
        for (JsonNode node : result.path("changes")) {
            changes.add(entry(node));
        }
        return new Page(changes, next, more);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void throttle(long started, int bytes) throws IOException {
        if (rate > 0) {
            long delay = bytes * 1_000_000_000L / rate - (System.nanoTime() - started);
            if (delay > 0) {
                try {
                    Thread.sleep(Duration.ofNanos(delay));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
        }
    }

    @Override
    public void download(Entry entry, Path target) throws IOException {
        long offset = 0;
        try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            do {
                long start = System.nanoTime();
                JsonNode result = post(op("read", entry.path()).put("revision", entry.revision()).put("offset", offset));
                byte[] data = result.has("data") ? result.get("data").binaryValue() : new byte[0];
                require(data != null && data.length <= CHUNK && (data.length > 0 || entry.size() == 0)
                        && HexFormat.of().formatHex(sha256().digest(data)).equals(result.path("sha256").asText()));
                offset += data.length;
                require(offset <= entry.size() && result.path("offset").asLong(-1) == offset
                        && result.path("done").asBoolean() == (offset == entry.size()));
                out.write(data);
                progress.report(entry.path(), offset, entry.size());
                throttle(start, data.length);
            } while (offset < entry.size());
        }
    }

    @Override
    public Entry upload(String path, Path source, String revision) throws IOException {
        MessageDigest hash = sha256();
        long size = 0;
        try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[128 * 1024];
            for (int n; (n = in.read(buf)) >= 0;) {
                hash.update(buf, 0, n);
                size += n;
            }
        }
        ObjectNode body = op("status", path).put("revision", revision).put("size", size)
                .put("sha256", HexFormat.of().formatHex(hash.digest()));
        JsonNode response = post(body);
        if (!response.path("done").asBoolean()) {
            long offset = response.path("offset").asLong(-1);
            require(offset >= 0 && offset <= size);
            try (InputStream in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                in.skipNBytes(offset);
                int max = rate > 0 ? (int) Math.min(CHUNK, rate) : CHUNK;
                while (offset < size) {
                    long start = System.nanoTime();
                    byte[] data = in.readNBytes((int) Math.min(size - offset, max));
                    require(data.length > 0);
                    JsonNode reply = post(body.deepCopy().put("op", "upload").put("offset", offset).put("data", data));
                    offset += data.length;
                    require(reply.path("offset").asLong(-1) == offset);
                    progress.report(path, offset, size);
                    throttle(start, data.length);
                }
            }
            response = post(body.put("op", "commit"));
        }
        Entry result = entry(response.path("entry"));
        require(path.equals(result.path()) && !result.directory() && size == result.size());
        return result;
    }

    @Override
    public Entry mkdir(String path) throws IOException {
        Entry created = entry(post(op("mkdir", path)).path("entry"));
        require(created.directory() && created.path().equals(path));
        return created;
    }

    @Override
    public void delete(String path, String revision) throws IOException {
        require(post(op("delete", path).put("revision", revision)).path("done").asBoolean());
    }

    List<Version> versions(String path) throws IOException {
        List<Version> result = new ArrayList<>();
        for (JsonNode node : post(op("versions", path)).path("versions")) {
            result.add(JSON.treeToValue(node, Version.class));
        }
        return result;
    }

    void restore(String path, String id, String revision) throws IOException {
        require(post(op("restore", path).put("version", id).put("revision", revision)).path("done").asBoolean());
    }
}
