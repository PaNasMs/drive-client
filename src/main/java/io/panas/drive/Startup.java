package io.panas.drive;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class Startup {
    private static final String RUN = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    private static final String NAME = "PaNas Drive";
    private static final String OS = System.getProperty("os.name");
    private static final boolean MAC = OS.startsWith("Mac");
    private static final Path FILE = Path.of(System.getProperty("user.home"), MAC
            ? "Library/LaunchAgents/io.panas.drive.plist" : ".config/autostart/paNas-drive.desktop");

    private Startup() { }

    static boolean enabled() {
        if (OS.startsWith("Windows")) {
            return Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN, NAME);
        }
        return Files.isRegularFile(FILE);
    }

    static void configure(boolean enable) throws IOException {
        String exe = System.getProperty("jpackage.app-path");
        if (enable && (exe == null || !Files.isExecutable(Path.of(exe)))) {
            throw new IOException("autostart");
        }
        try {
            if (OS.startsWith("Windows")) {
                if (enable) {
                    Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, RUN, NAME,
                            "\"" + exe + "\" --background");
                } else if (enabled()) {
                    Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN, NAME);
                }
            } else if (!enable) {
                Files.deleteIfExists(FILE);
            } else {
                Files.createDirectories(FILE.getParent());
                Files.writeString(FILE, MAC ? plist(exe) : desktop(exe));
            }
        } catch (IOException | RuntimeException ex) {
            throw new IOException("autostart", ex);
        }
    }

    private static String plist(String exe) {
        String path = exe.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <plist version="1.0"><dict>
                <key>Label</key><string>io.panas.drive</string>
                <key>ProgramArguments</key><array><string>%s</string><string>--background</string></array>
                <key>RunAtLoad</key><true/>
                </dict></plist>
                """.formatted(path);
    }

    private static String desktop(String exe) throws IOException {
        if (!exe.matches("[\\p{L}\\p{N}/_. +()-]+")) {
            throw new IOException("autostart");
        }
        return "[Desktop Entry]\nType=Application\nName=PaNas Drive\nExec=\"" + exe + "\" --background\n";
    }
}
