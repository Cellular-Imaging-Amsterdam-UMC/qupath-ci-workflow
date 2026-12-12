package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.analysis.features.ObjectMeasurements;
import qupath.lib.analysis.features.ObjectMeasurements.Compartments;
import qupath.lib.analysis.features.ObjectMeasurements.Measurements;
import qupath.lib.analysis.features.ObjectMeasurements.ShapeFeatures;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

public final class WorkflowMeasureObjects {
    private record Settings(boolean shape, boolean intensity) {
        Settings {
            if (!shape && !intensity)
                throw new IllegalArgumentException("Select shape or intensity features.");
        }
    }

    static Settings settings(JsonObject config) {
        // Old workflows disabled a group by saving an empty feature list.
        return new Settings(enabled(config, "shape", "shapeFeatures"),
                enabled(config, "intensity", "intensityStatistics"));
    }

    private static boolean enabled(JsonObject config, String group, String legacy) {
        return flag(config, group, !config.has(legacy) || !names(config, legacy).isEmpty());
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old = settings(config);
        var shape = new CheckBox("Shape features");
        shape.setSelected(old.shape());
        var intensity = new CheckBox("Intensity features");
        intensity.setSelected(old.intensity());
        return WorkflowImageSettings.show(owner, "Measurements", new VBox(10, shape, intensity),
                () -> Workflow.JSON.toJsonTree(new Settings(shape.isSelected(), intensity.isSelected())).getAsJsonObject());
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        return WorkflowImageObjects.process(gui, project, entries, folder.resolve("measurements.json"), "measuring objects",
                cancelled, progress, data -> {
                    var objects = measurementObjects(data.getHierarchy());
                    var server = data.getServer();
                    var features = ShapeFeatures.values();
                    var statistics = List.of(Measurements.values());
                    var regions = List.of(Compartments.CELL, Compartments.NUCLEUS, Compartments.CYTOPLASM);
                    for (var object : objects) {
                        WorkflowImageSettings.check(cancelled);
                        if (settings.shape())
                            ObjectMeasurements.addShapeMeasurements(object, server.getPixelCalibration(), features);
                        if (settings.intensity())
                            ObjectMeasurements.addIntensityMeasurements(server, object, 1, statistics, regions);
                    }
                    return new WorkflowImageObjects.Processed(!objects.isEmpty(), Map.of("measuredObjects", objects.size(),
                            "shape", settings.shape(), "intensity", settings.intensity(),
                            "channels", settings.intensity() ? server.getMetadata().getChannels().stream()
                                    .map(channel -> channel.getName()).toList() : List.of()));
                });
    }

    private WorkflowMeasureObjects() {}
}
