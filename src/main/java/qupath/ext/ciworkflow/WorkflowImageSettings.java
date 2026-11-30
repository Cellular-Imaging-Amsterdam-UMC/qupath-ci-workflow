
package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.event.ActionEvent;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Window;
import qupath.lib.images.servers.ImageServer;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

final class WorkflowImageSettings {
    static TextArea channels(List<String> values, ImageServer<?> server) {
        var channels = new TextArea(String.join("\n", values));
        channels.setPrefRowCount(3);
        channels.setPromptText("Available on the example image: " + server.getMetadata().getChannels().stream()
                .map(channel -> channel.getName()).collect(Collectors.joining(", ")));
        return channels;
    }

    static List<String> names(TextArea field) {
        return field.getText().lines().map(String::strip).filter(value -> !value.isEmpty()).distinct().toList();
    }

    static JsonObject show(Window owner, String title, VBox form, Supplier<JsonObject> settings) {
        var dialog = CiUi.<JsonObject>dialog();
        dialog.setTitle(title);
        dialog.setHeaderText(title);
        dialog.setGraphic(WorkflowIcon.view(24));
        dialog.setResultConverter(button -> null);
        dialog.setOnShowing(event -> {
            if (dialog.getDialogPane().getScene().getWindow() instanceof javafx.stage.Stage stage) WorkflowIcon.apply(stage);
        });
        dialog.initOwner(owner);
        dialog.initModality(Modality.NONE);
        dialog.setResizable(true);
        var problem = new Label();
        problem.setWrapText(true);
        form.getChildren().add(problem);
        form.setPrefWidth(440);
        var save = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        var pane = dialog.getDialogPane();
        pane.setContent(form);
        pane.getButtonTypes().setAll(ButtonType.CANCEL, save);
        ((Button)pane.lookupButton(save)).addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            try {
                dialog.setResult(settings.get());
                dialog.close();
            } catch (IllegalArgumentException e) {
                problem.setText(e.getMessage());
            }
        });
        return dialog.showAndWait().orElse(null);
    }

    static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException("Workflow stopped.");
    }

    private WorkflowImageSettings() {}
}
