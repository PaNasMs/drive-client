package io.panas.drive;

import java.nio.file.InvalidPathException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;

import static io.panas.drive.Ui.*;

final class ViewFolder {
    private final Desktop desktop;
    private final Folder current;
    private final ViewModal modal;
    private final TextField name = new TextField();
    private final TextField address = new TextField();
    private final PasswordField token = new PasswordField();
    private final TextField path = new TextField();
    private final CheckBox demand;
    private final ComboBox<Mode> direction;
    private final TextArea exclusions = new TextArea();
    private final TextField limit = new TextField();
    private final Label guidance;
    private final Button browse;
    private final boolean windows = System.getProperty("os.name").startsWith("Windows");
    private final List<Object> initial;
    private final String id;

    ViewFolder(Desktop desktop, Folder current) {
        this.desktop = desktop;
        this.current = current;
        id = current == null ? UUID.randomUUID().toString() : current.id();
        modal = new ViewModal(desktop, desktop.t(current == null ? "add" : "edit"), 640);
        name.setText(current == null ? "" : current.name());
        address.setText(current == null ? "" : current.address());
        address.setPromptText("https://nas.example.net");
        path.setText(current == null ? "" : current.local().toString());
        demand = new CheckBox(desktop.t("demand"));
        demand.setSelected(current != null && current.onDemand());
        direction = Desktop.combo(List.of(Mode.values()), current == null ? Mode.BOTH : current.mode(),
                mode -> desktop.t("mode." + mode.name()));
        exclusions.setPrefRowCount(3);
        exclusions.setWrapText(true);
        exclusions.setText(current == null ? "" : String.join("\n", current.excludes()));
        limit.setText(current == null ? "0" : Integer.toString(current.limitKiB()));
        guidance = label("", "muted");
        browse = button(desktop.t("browse"), "secondary", this::browse);
        initial = snapshot();
        modal.dirty(() -> !initial.equals(snapshot()));
        demand.selectedProperty().addListener((property, previous, enabled) -> updateMode());
        updateMode();
    }

    void show() {
        if (current == null) {
            connection();
        } else {
            local();
        }
        modal.show(current == null ? name : path);
    }

    private List<Object> snapshot() {
        return List.of(name.getText(), address.getText(), token.getText(), path.getText(),
                demand.isSelected(), direction.getValue(), exclusions.getText(), limit.getText());
    }

    private void connection() {
        VBox body = new VBox(16, field(desktop.t("name"), name, ""),
                field(desktop.t("nas"), address, ""), field(desktop.t("token"), token, desktop.t("tokenHelp")));
        modal.view(body, button(desktop.t("cancel"), "secondary", modal::dismiss),
                button(desktop.t("next"), "primary", () -> {
                    if (validateConnection()) {
                        local();
                        demand.requestFocus();
                    }
                }));
    }

    private boolean validateConnection() {
        if (name.getText().isBlank()) {
            modal.error(desktop.t("nameRequired"), name);
            return false;
        }
        try {
            URI uri = URI.create(address.getText().strip());
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (!http || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException error) {
            modal.error(desktop.t("status.address"), address);
            return false;
        }
        if (current == null && token.getText().isBlank()) {
            modal.error(desktop.t("status.token"), token);
            return false;
        }
        return true;
    }

    private void local() {
        Label location = label(desktop.t("local"), "field-label");
        location.setLabelFor(path);
        path.setAccessibleText(location.getText());
        HBox locationRow = new HBox(8, path, browse);
        locationRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(path, Priority.ALWAYS);
        VBox body = new VBox(16);
        if (current != null) {
            body.getChildren().add(field(desktop.t("name"), name, ""));
        }
        body.getChildren().addAll(demand, new VBox(4, location, locationRow, guidance),
                field(desktop.t("direction"), direction, ""));
        Button back = current == null ? button(desktop.t("back"), "secondary", this::connection)
                : button(desktop.t("cancel"), "secondary", modal::dismiss);
        modal.view(body, back, button(desktop.t("next"), "primary", () -> {
            if (validateLocal()) {
                advanced();
                exclusions.requestFocus();
            }
        }));
    }

    private void advanced() {
        VBox body = new VBox(16, field(desktop.t("exclude"), exclusions, desktop.t("excludeHelp")),
                field(desktop.t("limit"), limit, desktop.t("limitHelp")));
        modal.view(body, button(desktop.t("back"), "secondary", this::local),
                button(desktop.t(current == null ? "connect" : "save"), "primary", this::save));
    }

    private void updateMode() {
        boolean onDemand = demand.isSelected();
        Mode mode = direction.getValue();
        direction.getItems().setAll(onDemand ? List.of(Mode.BOTH, Mode.DOWNLOAD) : List.of(Mode.values()));
        direction.setValue(onDemand && mode == Mode.UPLOAD ? Mode.BOTH : mode);
        boolean driveLetter = onDemand && windows;
        browse.setVisible(!driveLetter);
        browse.setManaged(!driveLetter);
        String hint = desktop.t(driveLetter ? "driveHelp" : onDemand ? "mountHelp" : "copyHelp");
        if (current != null && current.onDemand() != onDemand) {
            if (windows) {
                hint = desktop.t(onDemand ? "switchWindowsOn" : "switchWindowsOff");
            } else {
                hint = desktop.t(onDemand ? "switchOn" : "switchOff");
            }
        }
        guidance.setText(hint);
    }

    private void browse() {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(desktop.t("local"));
        try {
            var directory = Path.of(path.getText()).toFile();
            if (directory.isDirectory()) {
                chooser.setInitialDirectory(directory);
            }
        } catch (InvalidPathException ignored) {
        }
        var chosen = chooser.showDialog(modal.stage());
        if (chosen != null) {
            path.setText(chosen.toString());
        }
    }

    private Path localPath() {
        String value = path.getText().strip();
        if (windows && demand.isSelected()) {
            if (!value.matches("[a-zA-Z]:[\\\\/]?")) {
                throw new InvalidPathException(value, "drive letter");
            }
            return Path.of(value.substring(0, 2).toUpperCase(java.util.Locale.ROOT) + "\\");
        }
        Path local = Path.of(value);
        if (!local.isAbsolute()) {
            throw new InvalidPathException(value, "absolute path");
        }
        return local.normalize();
    }

    private boolean validateLocal() {
        if (name.getText().isBlank()) {
            modal.error(desktop.t("nameRequired"), name);
            return false;
        }
        try {
            localPath();
        } catch (InvalidPathException error) {
            modal.error(desktop.t(windows && demand.isSelected() ? "driveHelp" : "pathRequired"), path);
            return false;
        }
        return true;
    }

    private void save() {
        int speed;
        try {
            speed = Integer.parseInt(limit.getText().strip());
            if (speed < 0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException error) {
            modal.error(desktop.t("limitInvalid"), limit);
            return;
        }
        List<String> excluded = exclusions.getText().lines().map(String::strip).filter(value -> !value.isBlank())
                .distinct().toList();
        if (excluded.stream().anyMatch(value -> value.startsWith("/") || value.contains("\\")
                || value.contains(":") || List.of(value.split("/")).contains(".."))) {
            modal.error(desktop.t("excludeHelp"), exclusions);
            return;
        }
        Folder folder = new Folder(id, name.getText().strip(), address.getText().strip(), localPath(),
                demand.isSelected(), direction.getValue(), excluded, speed, current != null && current.paused());
        String auth = token.getText().strip();
        modal.run(() -> {
            desktop.backend.save(folder, auth);
            return null;
        }, ignored -> {
            token.clear();
            modal.close();
            desktop.selectFolder(id);
        });
    }
}
