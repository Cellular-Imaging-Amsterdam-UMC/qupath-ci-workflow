package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.event.ActionEvent;
import javafx.geometry.Rectangle2D;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import javafx.stage.Screen;
import javafx.stage.Window;
import qupath.imagej.detect.cells.WatershedCellDetection;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.dialogs.ParameterPanelFX;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObjects;
import qupath.lib.plugins.TaskRunnerUtils;
import qupath.lib.plugins.parameters.ParameterList;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Use QuPath's detector and native controls, including stain/channel and calibrated units. */
public final class WorkflowWatershed {
    private WorkflowWatershed() {}

    static void validate(JsonObject config) {
        for (var entry : config.entrySet()) {
            if (!entry.getValue().isJsonPrimitive())
                throw new IllegalArgumentException("Invalid watershed parameter " + entry.getKey());
            var value = entry.getValue().getAsJsonPrimitive();
            if (value.isNumber() && !Double.isFinite(value.getAsDouble()))
                throw new IllegalArgumentException("Enter a finite value for " + entry.getKey());
        }
        for (String unit : List.of("Microns", "Pixels")) {
            if (config.has("maxArea"+unit) && config.has("minArea"+unit)
                    && config.get("minArea"+unit).getAsDouble() > config.get("maxArea"+unit).getAsDouble())
                throw new IllegalArgumentException("Minimum nucleus area exceeds maximum area.");
        }
    }

    private static ParameterList parameters(ImageData<BufferedImage> image, JsonObject settings) {
        validate(settings);
        var params = new WatershedCellDetection().getDefaultParameterList(image);
        for (var entry : settings.entrySet()) {
            var param = params.getParameters().get(entry.getKey());
            if (param == null || param.isHidden() || !param.setStringLastValue(Locale.US, entry.getValue().getAsString()))
                throw new IllegalArgumentException("Check " + entry.getKey() + " against the image type, channels and calibration.");
        }
        return params;
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        if (sample == null) throw new IllegalArgumentException("Choose a sample image first.");
        var dialog = CiUi.<JsonObject>dialog();
        dialog.initOwner(owner);
        dialog.setTitle("Watershed Cell Detection · Workflow settings");
        CiUi.stepHeader(dialog, "Watershed Cell Detection");
        dialog.setResizable(true);
        var error = new Label();
        error.setWrapText(true);
        ParameterList params;
        try {
            params = parameters(sample, config);
        } catch (IllegalArgumentException ex) {
            params = parameters(sample, new JsonObject());
            error.setText(ex.getMessage() + " Showing defaults for this image.");
        }
        var editor = new ParameterPanelFX(params);
        var scroll = new ScrollPane(editor.getPane());
        scroll.setFitToWidth(true);
        Rectangle2D screen = Screen.getScreensForRectangle(owner.getX(), owner.getY(), owner.getWidth(), owner.getHeight())
                .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
        scroll.setPrefViewportHeight(Math.min(620, screen.getHeight() * .60));
        scroll.setPrefViewportWidth(Math.min(560, screen.getWidth() * .75));
        var pane = dialog.getDialogPane();
        var note = new Label("Whole image · first Z plane and time point. Use a projection for stacks.");
        note.setWrapText(true);
        pane.setContent(new VBox(8, note, scroll, error));
        var save = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL, save);
        pane.lookupButton(save).addEventFilter(ActionEvent.ACTION, e -> {
            try {
                var values = Workflow.JSON.toJsonTree(editor.getParameters().getKeyValueParameters(false)).getAsJsonObject();
                parameters(sample, values);
                pane.setUserData(values);
            } catch (IllegalArgumentException ex) {
                error.setText(ex.getMessage());
                e.consume();
            }
        });
        dialog.setResultConverter(type -> type == save ? (JsonObject)pane.getUserData() : null);
        return dialog.showAndWait().orElse(null);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (gui != null)
            WorkflowImageObjects.applyOnFx(() -> WorkflowImageObjects.requireSaved(gui, project, entries, "detecting cells"));
        for (int i = 0; i < entries.size(); i++) {
            WorkflowImageSettings.check(cancelled);
            var entry = entries.get(i);
            progress.accept((double)i / entries.size(), entry.getImageName() + " · Watershed cell detection");
            var data = entry.readImageData();
            try (var server = data.getServer()) {
                parameters(data, config);
                var hierarchy = data.getHierarchy();
                var region = PathObjects.createAnnotationObject(ROIs.createRectangleROI(0, 0,
                        server.getWidth(), server.getHeight(), ImagePlane.getDefaultPlane()));
                region.setName("Watershed Cell Detection");
                hierarchy.addObject(region);
                hierarchy.getSelectionModel().setSelectedObject(region);
                var runner = TaskRunnerUtils.getDefaultInstance().createHeadlessTaskRunner();
                if (!new WatershedCellDetection().runPlugin(runner, data, config.toString()) || runner.isCancelled())
                    throw new IllegalStateException("Watershed detection failed for " + entry.getImageName());
                hierarchy.getSelectionModel().clearSelection();
                WorkflowImageObjects.saveObjects(gui, project, entry, data, "saving watershed cells", cancelled);
                progress.accept((i+1.0)/entries.size(), entry.getImageName() + " · " + region.nChildObjects() + " cells");
            }
        }
        return List.copyOf(entries);
    }
}
