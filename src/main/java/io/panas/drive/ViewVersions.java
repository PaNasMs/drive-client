package io.panas.drive;

import java.text.NumberFormat;
import java.time.Instant;
import java.util.List;
import javafx.scene.control.Button;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;

import static io.panas.drive.Ui.*;

final class ViewVersions {
    private final Desktop desktop;
    private final Folder folder;
    private final ViewModal modal;
    private final TextField path = new TextField();
    private final ListView<Version> versions = new ListView<>();
    private final Button restore;
    private String loadedPath = "";

    ViewVersions(Desktop desktop, Folder folder) {
        this.desktop = desktop;
        this.folder = folder;
        modal = new ViewModal(desktop, desktop.t("versions"), 640);
        restore = button(desktop.t("restore"), "primary", this::confirm);
        restore.setDisable(true);
        versions.setAccessibleText(desktop.t("versions"));
        versions.setPrefHeight(190);
        versions.setPlaceholder(label(desktop.t("findVersionsHelp"), "muted"));
        versions.setCellFactory(view -> new javafx.scene.control.ListCell<>() {
            @Override
            protected void updateItem(Version value, boolean empty) {
                super.updateItem(value, empty);
                setText(empty || value == null ? null : desktop.t("versionRow",
                        desktop.date(Instant.ofEpochSecond(0, value.savedNs())),
                        NumberFormat.getIntegerInstance(desktop.messages.locale()).format(value.size())));
            }
        });
        versions.getSelectionModel().selectedItemProperty().addListener((property, previous, next) -> updateRestore());
        path.textProperty().addListener((property, previous, next) -> updateRestore());
    }

    void show() {
        list();
        modal.show(path);
    }

    private void list() {
        VBox content = new VBox(12, label(folder.name(), "muted"),
                field(desktop.t("filePath"), path, desktop.t("filePathHelp")),
                button(desktop.t("findVersions"), "secondary", this::find), versions);
        modal.view(content, button(desktop.t("close"), "secondary", modal::dismiss), restore);
    }

    private void updateRestore() {
        restore.setDisable(!loadedPath.equals(path.getText().strip()) || versions.getSelectionModel().isEmpty());
    }

    private void find() {
        String file = path.getText().strip();
        if (file.isBlank() || file.startsWith("/") || file.contains("\\")
                || file.contains(":") || List.of(file.split("/")).contains("..")) {
            modal.error(desktop.t("filePathHelp"), path);
            return;
        }
        loadedPath = "";
        versions.getItems().clear();
        versions.setPlaceholder(label(desktop.t("findVersionsHelp"), "muted"));
        modal.run(() -> desktop.backend.versions(folder.id(), file), found -> {
            loadedPath = file;
            versions.setPlaceholder(label(desktop.t("noVersions"), "muted"));
            versions.getItems().setAll(found);
            updateRestore();
        });
    }

    private void confirm() {
        Version version = versions.getSelectionModel().getSelectedItem();
        String file = loadedPath;
        Button back = button(desktop.t("back"), "secondary", this::list);
        Button confirm = button(desktop.t("restore"), "danger", () ->
                modal.run(() -> {
                    desktop.backend.restore(folder.id(), file, version.id());
                    return null;
                }, ignored -> {
                    modal.close();
                    desktop.restored();
                }));
        modal.view(new VBox(12, label(file, "section-title"), label(desktop.t("restoreHelp"), "")), back, confirm);
        back.requestFocus();
    }
}
