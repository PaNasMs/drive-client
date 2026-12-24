package io.panas.drive;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class LocalFiles {
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³])(?:\\..*)?");
    private static final Pattern INVALID = Pattern.compile("[<>:\"\\\\|?*\\p{Cntrl}]");
    static final String DIRECTORY = "directory";

    record Fingerprint(String signature, String digest) {
    }

    private LocalFiles() {
    }

    static boolean valid(String path) {
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")
                    || INVALID.matcher(part).find() || RESERVED.matcher(part).matches()) {
                return false;
            }
        }
        return true;
    }

    static String key(String path) {
        return Normalizer.normalize(path, Normalizer.Form.NFC).toUpperCase(Locale.ROOT);
    }

    static boolean excluded(String path, List<String> excludes) {
        for (String part : path.split("/")) {
            String lower = part.toLowerCase(Locale.ROOT);
            if (lower.equals(".git") || lower.startsWith(".panasms-")) {
                return true;
            }
        }
        for (String exclude : excludes) {
            if (path.equals(exclude) || path.startsWith(exclude + "/")) {
                return true;
            }
        }
        return false;
    }

    static Map<String, String> scan(Path root, List<String> excludes,
                                    Map<String, Fingerprint> previous, Map<String, Fingerprint> scanned)
            throws IOException {
        Map<String, String> result = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (directory.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                String name = relative(root, directory);
                if (excluded(name, excludes)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                result.put(name, DIRECTORY);
                return valid(name) ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                String name = relative(root, file);
                if (!excluded(name, excludes)) {
                    if (attributes.isRegularFile() && valid(name)) {
                        String signature = attributes.fileKey() + ":" + attributes.size() + ":"
                                + attributes.lastModifiedTime() + ":" + attributes.creationTime();
                        Fingerprint fingerprint = previous.get(name);
                        if (attributes.fileKey() == null || fingerprint == null
                                || !signature.equals(fingerprint.signature())) {
                            fingerprint = new Fingerprint(signature, digest(file));
                        }
                        scanned.put(name, fingerprint);
                        result.put(name, fingerprint.digest());
                    } else {
                        result.put(name, "unsupported");
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(root.getFileSystem().getSeparator(), "/");
    }

    static String digest(Path file) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        try (InputStream input = Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS);
             DigestInputStream digestInput = new DigestInputStream(input, hash)) {
            digestInput.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    static Path resolve(Path root, String path) throws IOException {
        if (!valid(path)) {
            throw new IOException("Unsupported Drive path: " + path);
        }
        Path resolved = root;
        for (String part : path.split("/")) {
            resolved = resolved.resolve(part);
            if (Files.isSymbolicLink(resolved)) {
                throw new IOException("Symbolic link in Drive path: " + path);
            }
        }
        return resolved;
    }
}
