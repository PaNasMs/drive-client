package io.panas.drive;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

interface Secrets {
    String get(String id) throws IOException;
    void put(String id, String token) throws IOException;
    void remove(String id) throws IOException;

    static Secrets system(Path home) {
        if (System.getProperty("os.name").startsWith("Windows")) {
            return new Windows(home);
        }
        if (System.getProperty("os.name").startsWith("Mac")) {
            return new Keychain();
        }
        return new SecretService();
    }

    final class Windows implements Secrets {
        private final Path home;

        Windows(Path home) {
            this.home = home;
        }

        public String get(String id) throws IOException {
            byte[] data = Files.readAllBytes(home.resolve(id + ".dpapi"));
            return new String(Crypt32Util.cryptUnprotectData(data), StandardCharsets.US_ASCII);
        }

        public void put(String id, String token) throws IOException {
            Files.write(home.resolve(id + ".dpapi"), Crypt32Util.cryptProtectData(
                    token.getBytes(StandardCharsets.US_ASCII)), StandardOpenOption.CREATE_NEW);
        }

        public void remove(String id) throws IOException {
            Files.deleteIfExists(home.resolve(id + ".dpapi"));
        }
    }

    final class SecretService implements Secrets {
        private String execute(String id, String command, String input) throws IOException {
            ProcessBuilder builder = new ProcessBuilder("secret-tool", command);
            if ("store".equals(command)) {
                builder.command().add("--label=PaNas Drive");
            }
            builder.command().addAll(java.util.List.of("application", "io.panas.drive", "folder", id));
            Process process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                try (OutputStream out = process.getOutputStream()) {
                    out.write(input.getBytes(StandardCharsets.US_ASCII));
                }
                if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IOException("secret");
                }
                try (java.io.InputStream result = process.getInputStream()) {
                    return new String(result.readNBytes(128), StandardCharsets.US_ASCII).strip();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("secret", ex);
            } finally {
                process.destroy();
            }
        }

        public String get(String id) throws IOException {
            return execute(id, "lookup", "");
        }

        public void put(String id, String token) throws IOException {
            execute(id, "store", token);
        }

        public void remove(String id) throws IOException {
            execute(id, "clear", "");
        }
    }

    interface Security extends Library {
        int SecKeychainFindGenericPassword(Pointer keychain, int serviceLength, String service,
                int accountLength, String account, IntByReference length, PointerByReference password,
                PointerByReference item);
        int SecKeychainAddGenericPassword(Pointer keychain, int serviceLength, String service,
                int accountLength, String account, int length, byte[] password, PointerByReference item);
        int SecKeychainItemFreeContent(Pointer attrs, Pointer data);
        int SecKeychainItemDelete(Pointer item);
    }

    interface Core extends Library {
        void CFRelease(Pointer item);
    }

    final class Keychain implements Secrets {
        private static final String SERVICE = "io.panas.drive";
        private final Security security = Native.load("Security", Security.class);
        private final Core core = Native.load("CoreFoundation", Core.class);

        public String get(String id) throws IOException {
            IntByReference length = new IntByReference();
            PointerByReference password = new PointerByReference();
            check(security.SecKeychainFindGenericPassword(null, SERVICE.length(), SERVICE, id.length(), id,
                    length, password, null));
            try {
                if (length.getValue() != 64) {
                    throw new IOException("secret");
                }
                return new String(password.getValue().getByteArray(0, length.getValue()), StandardCharsets.US_ASCII);
            } finally {
                security.SecKeychainItemFreeContent(null, password.getValue());
            }
        }

        public void put(String id, String token) throws IOException {
            byte[] bytes = token.getBytes(StandardCharsets.US_ASCII);
            check(security.SecKeychainAddGenericPassword(null, SERVICE.length(), SERVICE, id.length(), id,
                    bytes.length, bytes, null));
        }

        public void remove(String id) throws IOException {
            PointerByReference item = new PointerByReference();
            int result = security.SecKeychainFindGenericPassword(null, SERVICE.length(), SERVICE,
                    id.length(), id, null, null, item);
            if (result == -25300) {
                return;
            }
            check(result);
            try {
                check(security.SecKeychainItemDelete(item.getValue()));
            } finally {
                core.CFRelease(item.getValue());
            }
        }

        private static void check(int status) throws IOException {
            if (status != 0) {
                throw new IOException("secret");
            }
        }
    }
}
