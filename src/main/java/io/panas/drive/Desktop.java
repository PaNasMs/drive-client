package io.panas.drive;

import java.awt.Desktop.Action;
import java.net.URI;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.concurrent.Task;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Separator;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;

import static io.panas.drive.Ui.*;

final class Desktop {
    enum Page { FOLDERS, ACTIVITY, SETTINGS }

    final Stage stage;
    final Backend backend;
    Messages messages;
    private final BorderPane shell = new BorderPane();
    private final Timeline timer;
    private Page page = Page.FOLDERS;
    private String selectedId;
    private boolean narrow;
    private boolean started;
    private Label state;
    private Label lastSync;
    private Label transfer;
    private Label detail;
    private ProgressBar progress;
    private Button sync;
    private ListView<String> events;
    private List<Activity> activity = List.of();
    private Label operation;
    private boolean working;
    private java.util.function.BooleanSupplier settingsDirty = () -> false;

    Desktop(Stage stage, Backend backend) {
        this.stage = stage;
        this.backend = backend;
        timer = new Timeline(new KeyFrame(Duration.seconds(1), event -> refresh()));
        timer.setCycleCount(Timeline.INDEFINITE);
        stage.showingProperty().addListener((property, previous, visible) -> {
            if (visible) {
                refresh();
                timer.play();
            } else {
                timer.stop();
            }
        });
    }

    void show() {
        if (!started) {
            started = true;
            Scene scene = new Scene(shell, 1050, 680);
            style(scene, backend.dark());
            shell.getStyleClass().add("shell");
            stage.setScene(scene);
            stage.setTitle("PaNas Drive");
            stage.setMinWidth(395);
            stage.setMinHeight(425);
            narrow = scene.getWidth() < 900;
            scene.widthProperty().addListener((property, oldWidth, width) -> {
                boolean compact = width.doubleValue() < 900;
                if (compact != narrow) {
                    narrow = compact;
                    navigation();
                }
            });
            render();
        }
        stage.show();
        stage.toFront();
    }

    static void style(Scene scene, boolean dark) {
        scene.getStylesheets().add(Desktop.class.getResource("desktop.css").toExternalForm());
        if (dark) {
            scene.getRoot().getStyleClass().add("dark");
        }
    }

    String t(String key, Object... args) {
        return messages.text(key, args);
    }

    void render() {
        messages = new Messages(backend.language());
        shell.getStyleClass().remove("dark");
        if (backend.dark()) {
            shell.getStyleClass().add("dark");
        }
        state = null;
        events = null;
        activity = List.of();
        operation = label("", "error");
        operation.setVisible(false);
        operation.managedProperty().bind(operation.visibleProperty());
        settingsDirty = () -> false;
        navigation();
        VBox content = switch (page) {
            case FOLDERS -> folders();
            case ACTIVITY -> activity();
            case SETTINGS -> settings();
        };
        content.getStyleClass().add("panel");
        shell.setCenter(scroll(content));
        refresh();
    }

    private void navigation() {
        if (narrow) {
            shell.setLeft(null);
            VBox navigation = new VBox(8, brand(), sectionPicker());
            navigation.getStyleClass().add("panel");
            BorderPane.setMargin(navigation, new javafx.geometry.Insets(0, 0, 12, 0));
            shell.setTop(navigation);
        } else {
            shell.setTop(null);
            VBox navigation = new VBox(8, brand(), new Separator());
            for (Page destination : Page.values()) {
                Button link = button(pageName(destination), "nav", () -> select(destination));
                link.setMaxWidth(Double.MAX_VALUE);
                if (destination == page) {
                    link.getStyleClass().add("selected");
                }
                navigation.getChildren().add(link);
            }
            navigation.getStyleClass().addAll("panel", "rail");
            BorderPane.setMargin(navigation, new javafx.geometry.Insets(0, 12, 0, 0));
            shell.setLeft(navigation);
        }
    }

    private HBox brand() {
        HBox brand = new HBox(10);
        brand.setAlignment(Pos.CENTER_LEFT);
        var icon = Desktop.class.getResource("/icon.png");
        if (icon != null) {
            ImageView image = new ImageView(new Image(icon.toExternalForm()));
            image.setFitWidth(32);
            image.setFitHeight(32);
            image.setPreserveRatio(true);
            brand.getChildren().add(image);
        }
        brand.getChildren().add(label("PaNas Drive", "brand"));
        return brand;
    }

    private ComboBox<Page> sectionPicker() {
        ComboBox<Page> sections = combo(List.of(Page.values()), page, this::pageName);
        sections.setAccessibleText(t("navigation"));
        sections.setMaxWidth(Double.MAX_VALUE);
        sections.setOnAction(event -> select(sections.getValue()));
        return sections;
    }

    private void select(Page destination) {
        if (destination == page) {
            return;
        }
        if (page == Page.SETTINGS && settingsDirty.getAsBoolean()) {
            ViewModal modal = new ViewModal(this, t("settings"), 440);
            Button keep = button(t("keepEditing"), "secondary", modal::dismiss);
            Button discard = button(t("discard"), "danger", () -> {
                modal.close();
                activate(destination);
            });
            modal.view(label(t("discardSettings"), ""), keep, discard);
            modal.stage().setOnHidden(event -> navigation());
            modal.show(keep);
            return;
        }
        activate(destination);
    }

    private void activate(Page destination) {
        page = destination;
        render();
        shell.getCenter().requestFocus();
    }

    private String pageName(Page value) {
        return t(switch (value) {
            case FOLDERS -> "folders";
            case ACTIVITY -> "activity";
            case SETTINGS -> "settings";
        });
    }

    void selectFolder(String id) {
        selectedId = id;
        activate(Page.FOLDERS);
        notice(t("saved"));
    }

    private VBox folders() {
        List<Folder> folders = backend.folders();
        Folder folder = folders.stream().filter(value -> value.id().equals(selectedId)).findFirst()
                .orElse(folders.isEmpty() ? null : folders.getFirst());
        Button add = button(t("add"), "primary", () -> new ViewFolder(this, null).show());
        VBox content = new VBox(16, header(label(t("folders"), "page-title"), add), operation);
        if (folder == null) {
            VBox empty = new VBox(8, label(t("empty"), "section-title"), label(t("emptyHelp"), "muted"));
            empty.getStyleClass().add("info-box");
            content.getChildren().add(empty);
            return content;
        }
        selectedId = folder.id();
        ComboBox<Folder> picker = combo(folders, folder, Folder::name);
        picker.setOnAction(event -> {
            selectedId = picker.getValue().id();
            render();
        });
        if (folders.size() > 1) {
            content.getChildren().add(field(t("connected"), picker, ""));
        }

        state = label("", "section-title");
        detail = label("", "muted");
        detail.managedProperty().bind(detail.visibleProperty());
        lastSync = label("", "muted");
        progress = new ProgressBar();
        progress.setAccessibleText(t("progress"));
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.managedProperty().bind(progress.visibleProperty());
        transfer = label("", "muted");
        transfer.managedProperty().bind(transfer.visibleProperty());
        VBox status = new VBox(8, state, detail, progress, transfer, lastSync);
        status.getStyleClass().add("info-box");
        content.getChildren().addAll(label(folder.name(), "section-title"), status,
                metadata(t("nas"), folder.address()), metadata(t("local"), folder.local().toString()),
                metadata(t("storageMode"), t(folder.onDemand() ? "demand" : "full")),
                metadata(t("direction"), t("mode." + folder.mode().name())));

        sync = button(t("sync"), "secondary", () -> {
            backend.sync(folder.id());
            refresh();
        });
        Button open = button(t("openFolder"), "secondary", () -> runPage(() -> {
            if (!java.awt.Desktop.isDesktopSupported() || !java.awt.Desktop.getDesktop().isSupported(Action.OPEN)
                    || !java.nio.file.Files.isDirectory(folder.local())) {
                throw new java.io.IOException("missing");
            }
            java.awt.Desktop.getDesktop().open(folder.local().toFile());
            return null;
        }, ignored -> refresh()));
        open.setDisable(folder.onDemand() && folder.paused());
        Button versions = button(t("versions"), "secondary", () -> new ViewVersions(this, folder).show());
        versions.setDisable(folder.paused());
        FlowPane actions = new FlowPane(8, 8, open, sync,
                button(t(folder.paused() ? "resume" : "pause"), "secondary", () ->
                        runPage(() -> {
                            backend.pause(folder.id(), !folder.paused());
                            return null;
                        }, ignored -> render())),
                versions,
                button(t("edit"), "secondary", () -> new ViewFolder(this, folder).show()),
                button(t("remove"), "secondary", () -> remove(folder)));
        if (folder.onDemand()) {
            Button release = button(t("freeSpace"), "secondary", () -> freeSpace(folder));
            release.setDisable(folder.paused());
            actions.getChildren().add(release);
        }
        content.getChildren().add(actions);
        return content;
    }

    private VBox metadata(String name, String value) {
        Label heading = label(name, "field-label");
        Label text = label(value, "muted");
        text.setTooltip(new Tooltip(value));
        return new VBox(4, heading, text);
    }

    private void freeSpace(Folder folder) {
        ViewModal modal = new ViewModal(this, t("freeSpace"), 440);
        Button cancel = button(t("cancel"), "secondary", modal::dismiss);
        Button release = button(t("freeSpace"), "primary", () ->
                modal.run(() -> backend.freeSpace(folder.id()), count -> {
                    modal.close();
                    notice(t("spaceFreed", count));
                    refresh();
                }));
        modal.view(new VBox(8, label(folder.name(), "section-title"), label(t("freeSpaceHelp"), "")),
                cancel, release);
        modal.show(cancel);
    }

    void restored() {
        notice(t("restored"));
        refresh();
    }

    private void remove(Folder folder) {
        ViewModal modal = new ViewModal(this, t("remove"), 440);
        Button cancel = button(t("cancel"), "secondary", modal::dismiss);
        Button remove = button(t("removeFolder"), "danger", () ->
                modal.run(() -> {
                    backend.remove(folder.id());
                    return null;
                }, ignored -> {
                    modal.close();
                    render();
                }));
        modal.view(new VBox(8, label(folder.name(), "section-title"), label(t("removeHelp"), "")),
                cancel, remove);
        modal.show(cancel);
    }

    private VBox activity() {
        events = new ListView<>();
        events.setAccessibleText(t("activity"));
        events.setPrefHeight(450);
        events.setPlaceholder(label(t("emptyActivity"), "muted"));
        VBox content = new VBox(16, label(t("activity"), "page-title"), events);
        VBox.setVgrow(events, Priority.ALWAYS);
        return content;
    }

    private VBox settings() {
        ComboBox<String> languages = combo(List.of("en", "ru", "uk"), backend.language(), value -> switch (value) {
            case "ru" -> "Русский";
            case "uk" -> "Українська";
            default -> "English";
        });
        ComboBox<Boolean> themes = combo(List.of(false, true), backend.dark(),
                dark -> t(dark ? "dark" : "light"));
        CheckBox autostart = new CheckBox(t("autostart"));
        autostart.setSelected(backend.autostart());
        CheckBox update = new CheckBox(t("autoUpdate"));
        update.setSelected(backend.autoUpdate());
        settingsDirty = () -> !languages.getValue().equals(backend.language())
                || themes.getValue() != backend.dark() || autostart.isSelected() != backend.autostart()
                || update.isSelected() != backend.autoUpdate();
        Button save = button(t("save"), "primary", () -> {
            boolean startAtSignIn = autostart.isSelected();
            boolean checkForUpdates = update.isSelected();
            String language = languages.getValue();
            boolean dark = themes.getValue();
            runPage(() -> {
                if (startAtSignIn != backend.autostart()) {
                    backend.autostart(startAtSignIn);
                }
                return null;
            }, ignored -> {
                backend.autoUpdate(checkForUpdates);
                backend.appearance(language, dark);
                render();
                notice(t("saved"));
            });
        });
        Button check = button(t("checkUpdate"), "secondary", () ->
                runPage(backend::checkUpdate, url -> {
                    if (url.isBlank()) {
                        notice(t("upToDate"));
                        return;
                    }
                    showUpdate(url);
                }));
        VBox preferences = new VBox(16, field(t("language"), languages, ""), field(t("theme"), themes, ""),
                autostart, update, new FlowPane(8, 8, save, check));
        preferences.setMaxWidth(560);
        return new VBox(16, label(t("settings"), "page-title"), operation, preferences, new Separator(),
                button(t("quit"), "secondary", backend::quit));
    }

    void showUpdate(String url) {
        ViewModal modal = new ViewModal(this, t("updateAvailable"), 440);
        Button cancel = button(t("cancel"), "secondary", modal::dismiss);
        Button open = button(t("release"), "primary", () -> modal.run(() -> {
            if (!java.awt.Desktop.isDesktopSupported() || !java.awt.Desktop.getDesktop().isSupported(Action.BROWSE)) {
                throw new java.io.IOException("update");
            }
            java.awt.Desktop.getDesktop().browse(URI.create(url));
            return null;
        }, ignored -> modal.close()));
        modal.view(label(t("releaseHelp"), ""), cancel, open);
        modal.show(cancel);
    }

    private void refresh() {
        if (state != null && selectedId != null) {
            Status status = backend.status(selectedId);
            state.setText(messages.status(status.key()));
            String reason = status.detail();
            detail.setText(reason == null ? "" : reason);
            detail.setVisible(!detail.getText().isBlank());
            progress.setVisible(status.busy());
            double fraction = status.total() > 0
                    ? Math.clamp((double) status.bytes() / status.total(), 0, 1) : -1;
            progress.setProgress(fraction);
            transfer.setVisible(status.busy() && fraction >= 0);
            if (transfer.isVisible()) {
                transfer.setText(NumberFormat.getPercentInstance(messages.locale()).format(fraction));
            }
            lastSync.setText(status.lastSync() == null ? t("noSync") : t("lastSync", date(status.lastSync())));
            sync.setDisable(status.busy() || "paused".equals(status.key()) || working);
        }
        if (events != null) {
            List<Activity> latest = backend.activity();
            if (!activity.equals(latest)) {
                int selected = events.getSelectionModel().getSelectedIndex();
                Activity active = selected >= 0 && selected < activity.size() ? activity.get(selected) : null;
                activity = List.copyOf(latest);
                events.getItems().setAll(activity.stream().map(this::activityText).toList());
                if (active != null && activity.contains(active)) {
                    events.getSelectionModel().select(activity.indexOf(active));
                }
            }
        }
    }

    private String activityText(Activity event) {
        String name = backend.folders().stream().filter(folder -> folder.id().equals(event.id()))
                .map(Folder::name).findFirst().orElse(t("removedFolder"));
        return t("event", date(event.time()), name, messages.status(event.key()), event.path());
    }

    String date(Instant instant) {
        return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(messages.locale())
                .withZone(ZoneId.systemDefault()).format(instant);
    }

    private void notice(String text) {
        operation.getStyleClass().remove("error");
        operation.setText(text);
        operation.setVisible(true);
        Label displayed = operation;
        PauseTransition timeout = new PauseTransition(Duration.seconds(8));
        timeout.setOnFinished(event -> {
            if (displayed.getText().equals(text)) {
                displayed.setVisible(false);
            }
        });
        timeout.play();
    }

    private <T> void runPage(Callable<T> action, Consumer<T> success) {
        if (working) {
            return;
        }
        working = true;
        shell.getCenter().setDisable(true);
        notice(t("working"));
        execute(action, result -> {
            working = false;
            shell.getCenter().setDisable(false);
            operation.setVisible(false);
            success.accept(result);
        }, error -> {
            working = false;
            shell.getCenter().setDisable(false);
            operation.getStyleClass().add("error");
            operation.setText(error);
            operation.setVisible(true);
        });
    }

    <T> void execute(Callable<T> action, Consumer<T> success, Consumer<String> failure) {
        Task<T> task = new Task<>() {
            @Override
            protected T call() throws Exception {
                return action.call();
            }
        };
        task.setOnSucceeded(event -> success.accept(task.getValue()));
        task.setOnFailed(event -> {
            Throwable error = task.getException();
            String key = Objects.toString(error.getMessage(), "failed");
            if (error instanceof RemoteFailure remote) {
                key = remote.status() == 404 ? "missing" : key;
            }
            failure.accept(messages.status(key));
        });
        Thread.startVirtualThread(task);
    }

    static <T> ComboBox<T> combo(List<T> values, T current, java.util.function.Function<T, String> formatter) {
        ComboBox<T> combo = new ComboBox<>();
        combo.getItems().setAll(values);
        combo.setConverter(new javafx.util.StringConverter<>() {
            @Override
            public String toString(T value) {
                return value == null ? "" : formatter.apply(value);
            }

            @Override
            public T fromString(String value) {
                return null;
            }
        });
        combo.setValue(current);
        return combo;
    }
}
