package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.event.ActionEvent;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.scripting.languages.GroovyLanguage;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.scripting.QP;
import qupath.lib.scripting.ScriptParameters;

import javax.script.ScriptException;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowGroovy {
    private static final int MAX_SCRIPT_BYTES = 512 * 1024;
    private static final String DEFAULT_NAME = "workflow-step.groovy";
    private static final String STARTER = """
            // Runs once per workflow image. Inspect or update its QuPath objects here.
            println getCurrentImageName()
            """;

    record Settings(String scriptName, String script) {
        Settings {
            if (!scriptName.matches("(?i)[\\p{L}\\p{N}_-][\\p{L}\\p{N}_. -]{0,87}\\.groovy")
                    || scriptName.matches("(?i)(CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³])\\..*"))
                throw new IllegalArgumentException("Enter a .groovy filename without folders.");
            if (script.isBlank() || script.getBytes(StandardCharsets.UTF_8).length > MAX_SCRIPT_BYTES)
                throw new IllegalArgumentException("Enter a Groovy script of up to 512 KiB.");
        }
    }

    static Settings settings(JsonObject config) {
        return new Settings(text(config, "scriptName", DEFAULT_NAME).strip(), text(config, "script", ""));
    }

    private static String text(JsonObject config, String key, String fallback) {
        var value = config.get(key);
        if (value == null) return fallback;
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) return value.getAsString();
        throw new IllegalArgumentException("QuPath Script " + key + " must be text.");
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var dialog = CiUi.<JsonObject>dialog();
        dialog.initOwner(owner);
        dialog.setTitle("QuPath Script · Workflow settings");
        CiUi.stepHeader(dialog, "QuPath Script");
        dialog.setResizable(true);
        var name = new TextField(text(config, "scriptName", DEFAULT_NAME));
        name.setId("workflow-groovy-name");
        var filename = new Label("Script name");
        filename.setLabelFor(name);
        HBox.setHgrow(name, Priority.ALWAYS);
        var editor = new TextArea(text(config, "script", STARTER));
        editor.setId("workflow-groovy-source");
        editor.setAccessibleText("Groovy script");
        editor.setStyle("-fx-font-family: monospace;");
        editor.setPrefRowCount(20);
        var help = new Label("Runs once per workflow image and saves the updated QuPath objects.");
        var error = new Label();
        error.setWrapText(true);
        error.setMinHeight(Region.USE_PREF_SIZE);
        error.managedProperty().bind(error.textProperty().isNotEmpty());
        var importScript = CiUi.button("Import Groovy…");
        importScript.setOnAction(event -> {
            var chooser = new FileChooser();
            chooser.setTitle("Import QuPath Groovy script");
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Groovy script", "*.groovy"));
            var file = chooser.showOpenDialog(dialog.getDialogPane().getScene().getWindow());
            if (file == null) return;
            try {
                if (Files.size(file.toPath()) > MAX_SCRIPT_BYTES)
                    throw new IOException("Groovy scripts can be up to 512 KiB.");
                var source = Files.readString(file.toPath());
                if (source.startsWith("\ufeff")) source = source.substring(1);
                name.setText(file.getName());
                editor.setText(source);
                error.setText("");
            } catch (IOException failure) {
                error.setText(failure.getMessage());
            }
        });
        var pane = dialog.getDialogPane();
        var content = new VBox(8, help, new HBox(8, filename, name, importScript), editor, error);
        VBox.setVgrow(editor, Priority.ALWAYS);
        pane.setContent(content);
        pane.setPrefWidth(720);
        dialog.setOnShown(event -> {
            if (pane.getScene().getWindow() instanceof Stage stage) {
                stage.setMinWidth(560);
                stage.setMinHeight(340);
            }
        });
        var save = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL, save);
        pane.lookupButton(save).addEventFilter(ActionEvent.ACTION, event -> {
            var candidate = new JsonObject();
            candidate.addProperty("scriptName", name.getText().strip());
            candidate.addProperty("script", editor.getText());
            try {
                settings(candidate);
                pane.setUserData(candidate);
            } catch (IllegalArgumentException failure) {
                error.setText(failure.getMessage());
                event.consume();
            }
        });
        dialog.setResultConverter(type -> type == save ? (JsonObject) pane.getUserData() : null);
        return dialog.showAndWait().orElse(null);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        var source = Files.writeString(folder.resolve(settings.scriptName()), settings.script());
        if (gui != null)
            WorkflowImageObjects.applyOnFx(() -> WorkflowImageObjects.requireSaved(gui, project, entries, "running the QuPath script"));
        try (var log = Files.newBufferedWriter(folder.resolve("script.log"))) {
            for (int i = 0; i < entries.size(); i++) {
                WorkflowImageSettings.check(cancelled);
                var entry = entries.get(i);
                progress.accept((double) i / entries.size(), entry.getImageName() + " · Running " + settings.scriptName());
                log.write("[" + entry.getID() + "] " + entry.getImageName());
                log.newLine();
                var data = entry.readImageData();
                try (var server = data.getServer()) {
                    try {
                        GroovyLanguage.getInstance().execute(ScriptParameters.builder()
                                .setProject(project).setImageData(data)
                                .setFile(source.toFile()).setScript(settings.script())
                                .setDefaultImports(QP.getCoreClasses()).setDefaultStaticImports(List.of(QP.class))
                                .setBatchIndex(i).setBatchSize(entries.size()).setBatchSaveResult(true)
                                .setWriter(log).setErrorWriter(log).doUpdateHierarchy(true).useCompiled(true).build());
                    } catch (ScriptException error) {
                        throw new IOException(entry.getImageName() + " · " + error.getMessage(), error);
                    }
                    save(gui, project, entry, data, cancelled);
                } finally {
                    log.newLine();
                    log.flush();
                }
                progress.accept((i + 1.0) / entries.size(), entry.getImageName() + " · Script changes saved");
            }
        }
        return List.copyOf(entries);
    }

    private static void save(QuPathGUI gui, Project<BufferedImage> project, ProjectImageEntry<BufferedImage> entry,
            ImageData<BufferedImage> data, BooleanSupplier cancelled) throws Exception {
        WorkflowImageSettings.check(cancelled);
        if (gui == null) {
            entry.saveImageData(data);
            return;
        }
        WorkflowImageObjects.applyOnFx(() -> {
            WorkflowImageSettings.check(cancelled);
            var open = WorkflowImageObjects.requireSaved(gui, project, List.of(entry), "saving the QuPath script results");
            entry.saveImageData(data);
            for (var shown : open) {
                if (shown.getImageType() != data.getImageType()) shown.setImageType(data.getImageType());
                if (!shown.getServer().getMetadata().equals(data.getServer().getMetadata()))
                    shown.updateServerMetadata(data.getServer().getMetadata());
                var stains = data.getColorDeconvolutionStains();
                if (stains != null && !stains.equals(shown.getColorDeconvolutionStains()))
                    shown.setColorDeconvolutionStains(stains);
                WorkflowImageObjects.refreshHierarchy(shown, data);
            }
            return null;
        });
    }

    private WorkflowGroovy() {}
}
