package io.panas.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

final class Updates {
    private static final String REPO = "PaNasMs/drive-client";

    private Updates() { }

    static String check() throws IOException {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + REPO
                    + "/releases/latest")).timeout(Duration.ofSeconds(20)).build();
            HttpResponse<byte[]> response = client.send(request,
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 1024 * 1024));
            if (response.statusCode() != 200) {
                throw new IOException("update");
            }
            String tag = new ObjectMapper().readTree(response.body()).path("tag_name").asText();
            String installed = Updates.class.getPackage().getImplementationVersion();
            if (!tag.matches("v[0-9]+[.][0-9]+[.][0-9]+") || installed == null) {
                throw new IOException("update");
            }
            return compare(tag.substring(1), installed) > 0
                    ? "https://github.com/" + REPO + "/releases/tag/" + tag : "";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("update", ex);
        } catch (IOException | IllegalArgumentException ex) {
            throw new IOException("update", ex);
        }
    }

    static int compare(String first, String second) {
        String[] a = first.split("[.]");
        String[] b = second.split("[.]");
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(Integer.parseInt(a[i]), Integer.parseInt(b[i]));
            if (order != 0) {
                return order;
            }
        }
        return 0;
    }
}
