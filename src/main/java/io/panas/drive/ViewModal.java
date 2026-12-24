package io.panas.drive;

import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import static io.panas.drive.Ui.*;

final class ViewModal {
    private final Desktop desktop;
    private final Stage stage = new Stage(StageStyle.UTILITY);
    private final Label issue = label("", "error");
    private final ScrollPane body = scroll(new VBox());
    private final FlowPane footer = new FlowPane(8, 8);
    private final Button exit;
    private BooleanSupplier dirty = () -> false;
    private Runnable keepEditing;
    private boolean busy;

    ViewModal(Desktop desktop, String title, int width) {
        this.desktop = desktop;
        stage.initOwner(desktop.stage);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setTitle(title);
        stage.setOnCloseRequest(event -> {
            event.consume();
            dismiss();
        });

        SVGPath glyph = new SVGPath();
        glyph.setContent("M19,6.41L17.59,5L12,10.59L6.41,5L5,6.41L10.59,12L5,17.59L6.41,19L12,13.41L17.59,19L19,17.59L13.41,12L19,6.41Z");
        glyph.getStyleClass().add("glyph");
        exit = button("", "close", this::dismiss);
        exit.setGraphic(glyph);
        exit.setAccessibleText(desktop.t("close"));
        exit.setTooltip(new Tooltip(desktop.t("close")));

        footer.setAlignment(Pos.CENTER_RIGHT);
        body.setFitToWidth(true);
        body.setPrefViewportHeight(330);
        issue.setVisible(false);
        issue.setFocusTraversable(true);
        issue.managedProperty().bind(issue.visibleProperty());
        VBox shell = new VBox(12, header(label(title, "section-title"), exit), body, issue, footer);
        shell.getStyleClass().add("modal");
        VBox.setVgrow(body, Priority.ALWAYS);
        Scene scene = new Scene(shell, Math.min(width, desktop.stage.getWidth() - 24),
                Math.min(width <= 440 ? 260 : 565, desktop.stage.getHeight() - 36));
        Desktop.style(scene, desktop.backend.dark());
        scene.addEventHandler(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ESCAPE && !event.isConsumed()) {
                event.consume();
                dismiss();
            }
        });
        stage.setScene(scene);
        stage.setMinWidth(330);
        stage.setMinHeight(230);
    }

    void dirty(BooleanSupplier dirty) {
        this.dirty = dirty;
    }

    void view(Node content, Button... actions) {
        VBox wrapped = new VBox(content);
        wrapped.getStyleClass().add("modal-body");
        body.setContent(wrapped);
        body.setVvalue(0);
        footer.getChildren().setAll(actions);
        issue.setVisible(false);
    }

    void show(Node focus) {
        stage.show();
        javafx.application.Platform.runLater(focus::requestFocus);
    }

    Stage stage() {
        return stage;
    }

    void close() {
        stage.hide();
    }

    void dismiss() {
        if (busy) {
            return;
        }
        if (keepEditing != null) {
            keepEditing.run();
            return;
        }
        if (!dirty.getAsBoolean()) {
            close();
            return;
        }
        Node previous = body.getContent();
        double scroll = body.getVvalue();
        Node[] actions = footer.getChildren().toArray(Node[]::new);
        Node focused = stage.getScene().getFocusOwner();
        boolean showedIssue = issue.isVisible();
        keepEditing = () -> {
            keepEditing = null;
            body.setContent(previous);
            body.setVvalue(scroll);
            footer.getChildren().setAll(actions);
            issue.setVisible(showedIssue);
            if (focused != null) {
                focused.requestFocus();
            }
        };
        Button keep = button(desktop.t("keepEditing"), "secondary", this::dismiss);
        view(label(desktop.t("discardHelp"), ""), keep, button(desktop.t("discard"), "danger", this::close));
        keep.requestFocus();
    }

    void error(String text, Node focus) {
        issue.getStyleClass().add("error");
        issue.setText(text);
        issue.setVisible(true);
        focus.requestFocus();
    }

    <T> void run(Callable<T> action, Consumer<T> success) {
        if (busy) {
            return;
        }
        setBusy(true);
        desktop.execute(action, result -> {
            setBusy(false);
            success.accept(result);
        }, cause -> {
            setBusy(false);
            error(cause, issue);
        });
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        exit.setDisable(busy);
        body.setDisable(busy);
        footer.setDisable(busy);
        issue.getStyleClass().remove("error");
        issue.setText(desktop.t("working"));
        issue.setVisible(busy);
    }
}
