package io.panas.drive;

import java.awt.AWTException;
import java.awt.EventQueue;
import java.awt.MenuItem;
import java.awt.PopupMenu;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.image.Image;
import javafx.stage.Stage;
import javax.imageio.ImageIO;

public final class Launcher {
    private Launcher() { }

    public static void main(String[] args) {
        Application.launch(Window.class, args);
    }

    public static final class Window extends Application {
        private Backend backend;
        private FileChannel channel;
        private FileLock lock;
        private TrayIcon icon;
        private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
                Thread.ofPlatform().daemon().name("drive-desktop").factory());

        @Override
        public void start(Stage stage) throws IOException {
            boolean smoke = getParameters().getRaw().contains("--smoke-test");
            Path home = smoke ? Files.createTempDirectory("drive-ui-")
                    : Path.of(System.getProperty("user.home"), ".panas-drive");
            Files.createDirectories(home);
            if (Files.isSymbolicLink(home)) {
                throw new IOException("unsafe");
            }
            channel = FileChannel.open(home.resolve("client.lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            lock = channel.tryLock();
            Path signal = home.resolve("show");
            if (lock == null) {
                if (!Files.exists(signal)) {
                    Files.createFile(signal);
                }
                Platform.exit();
                return;
            }
            backend = new Backend(home, Secrets.system(home), Platform::exit);
            Desktop desktop = new Desktop(stage, backend);
            stage.getIcons().add(new Image(Launcher.class.getResource("/icon.png").toExternalForm()));
            if (smoke) {
                desktop.show();
                javafx.animation.PauseTransition shown = new javafx.animation.PauseTransition(
                        javafx.util.Duration.seconds(1));
                shown.setOnFinished(event -> {
                    stage.hide();
                    Platform.exit();
                });
                shown.play();
                return;
            }
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    if (Files.deleteIfExists(signal)) {
                        Platform.runLater(desktop::show);
                    }
                } catch (IOException ex) {
                    System.err.println("Cannot read the window activation signal");
                }
            }, 1, 1, TimeUnit.SECONDS);
            if (SystemTray.isSupported()) {
                Platform.setImplicitExit(false);
                EventQueue.invokeLater(() -> tray(desktop));
            }
            if (!SystemTray.isSupported() || !getParameters().getRaw().contains("--background")) {
                desktop.show();
            }
            scheduler.scheduleWithFixedDelay(() -> checkUpdates(desktop), 30, 86400, TimeUnit.SECONDS);
        }

        private void checkUpdates(Desktop desktop) {
            if (backend.autoUpdate()) {
                try {
                    String link = backend.checkUpdate();
                    if (!link.isEmpty()) {
                        Platform.runLater(() -> {
                            if (desktop.stage.isShowing()) {
                                desktop.showUpdate(link);
                            } else if (icon != null) {
                                icon.displayMessage("PaNas Drive", new Messages(backend.language()).text("updateAvailable"),
                                        TrayIcon.MessageType.INFO);
                            }
                        });
                    }
                } catch (IOException ex) {
                    System.err.println("Update check unavailable");
                }
            }
        }

        private void tray(Desktop desktop) {
            try {
                PopupMenu menu = new PopupMenu();
                MenuItem open = new MenuItem("PaNas Drive");
                open.addActionListener(event -> Platform.runLater(desktop::show));
                MenuItem quit = new MenuItem(new Messages(backend.language()).text("quit"));
                quit.addActionListener(event -> Platform.exit());
                menu.add(open);
                menu.add(quit);
                icon = new TrayIcon(ImageIO.read(Launcher.class.getResource("/icon.png")), "PaNas Drive", menu);
                icon.setImageAutoSize(true);
                icon.addActionListener(event -> Platform.runLater(desktop::show));
                SystemTray.getSystemTray().add(icon);
            } catch (AWTException | IOException | RuntimeException ex) {
                Platform.runLater(() -> {
                    Platform.setImplicitExit(true);
                    desktop.show();
                });
            }
        }

        @Override
        public void stop() throws IOException {
            scheduler.shutdownNow();
            if (icon != null) {
                SystemTray.getSystemTray().remove(icon);
            }
            try {
                if (backend != null) {
                    backend.close();
                }
            } finally {
                if (lock != null) {
                    lock.release();
                }
                if (channel != null) {
                    channel.close();
                }
            }
        }
    }
}
