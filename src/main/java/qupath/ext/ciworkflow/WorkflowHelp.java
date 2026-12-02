package qupath.ext.ciworkflow;

import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Objects;

final class WorkflowHelp {
    static void show(QuPathGUI gui, Window owner) {
        var dialog = CiUi.<Void>dialog();
        dialog.initModality(Modality.NONE);
        dialog.initOwner(owner);
        dialog.setTitle("CI Workflow · AI Help");
        dialog.setResizable(true);
        var heading = new Label("CI Workflow · AI Help", WorkflowIcon.view(24));
        heading.getStyleClass().add("workflow-title");
        var client = new ComboBox<String>();
        client.getItems().setAll("Codex", "Claude Code");
        client.getSelectionModel().selectFirst();
        var prompt = new TextArea("""
                Help me design or run a CI Workflow for my current QuPath project.
                Read the qupath-ci-workflow skill with ci_read_skill, then call workflow_context.
                Use the installed step skills when choosing parameters. Check image, object and
                measurement connections, and confirm the intended workflow and image IDs.
                Read qupath-ci-groovy before adding a QuPath Script step.
                Use MCP to run a workflow only on one selected image. If multiple images are
                selected, tell me to start the workflow myself in QuPath.

                My microscopy goal:
                """);
        prompt.setWrapText(true);
        prompt.setPrefRowCount(6);
        var setup = new TextArea();
        setup.setEditable(false);
        setup.setWrapText(true);
        setup.setPrefRowCount(3);
        var status = new Label();
        status.setWrapText(true);
        var open = CiUi.button("Local MCP…");
        open.setOnAction(e -> {
            try { server().getMethod("show", QuPathGUI.class).invoke(null, gui); }
            catch (ReflectiveOperationException error) { status.setText("Install CI MCP Server to use these tools."); }
        });
        var copy = CiUi.button("Copy MCP command");
        var copyPrompt = CiUi.button("Copy prompt");
        copyPrompt.setOnAction(e -> copy(prompt.getText(), status));
        copy.setOnAction(e -> copy(setup.getText(), status));
        var skill = CiUi.button("Download skill…");
        skill.setOnAction(e -> {
            var chooser = new FileChooser();
            chooser.setInitialFileName("SKILL.md");
            var file = chooser.showSaveDialog(owner);
            if (file != null) try (var source = Objects.requireNonNull(
                    WorkflowHelp.class.getResourceAsStream("/META-INF/qupath-ci/skills/qupath-ci-workflow/SKILL.md"))) {
                Files.writeString(file.toPath(), new String(source.readAllBytes(), StandardCharsets.UTF_8));
                status.setText("Saved " + file.getName());
            } catch (IOException error) { status.setText(error.getMessage()); }
        });
        Runnable refresh = () -> {
            try {
                var adapter = server().getMethod("adapter").invoke(null);
                var descriptor = server().getMethod("descriptor").invoke(null);
                String python = System.getenv("QUPATH_FULL_PYTHON");
                String prefix = "Codex".equals(client.getValue()) ? "codex mcp add " :
                        "claude mcp add --transport stdio --scope local ";
                setup.setText(adapter == null || descriptor == null ? "" : prefix + "qupath-ci -- " +
                        quote(python == null ? "python" : python) + " -u " + quote(adapter.toString()) +
                        " --session " + quote(descriptor.toString()));
                status.setText(setup.getText().isEmpty() ? "Open a local project and start Local MCP." : "Local MCP is ready.");
            } catch (ReflectiveOperationException error) {
                setup.clear();
                status.setText("Install CI MCP Server to connect a client.");
            }
            copy.setDisable(setup.getText().isEmpty());
        };
        client.valueProperty().addListener((obs,before,after)->refresh.run());
        var refreshButton = CiUi.button("Refresh");
        refreshButton.setOnAction(e -> refresh.run());
        var content = new VBox(8, heading, new HBox(8, new Label("AI client"), client, open, refreshButton),
                status, new Label("Client setup"), setup, copy, new Label("Analysis prompt"), prompt,
                new HBox(8, copyPrompt, skill));
        content.setPrefWidth(640);
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        refresh.run();
        dialog.show();
    }

    private static Class<?> server() throws ClassNotFoundException {
        return Class.forName("qupath.ext.cimcp.CIMcpServer", true, WorkflowHelp.class.getClassLoader());
    }

    private static String quote(String value) { return "'" + value.replace("'", "''") + "'"; }

    private static void copy(String value, Label status) {
        var content = new ClipboardContent();
        content.putString(value);
        if (Clipboard.getSystemClipboard().setContent(content)) status.setText("Copied to clipboard.");
    }
}
