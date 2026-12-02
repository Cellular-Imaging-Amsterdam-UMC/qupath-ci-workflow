package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.analysis.features.ObjectMeasurements;
import qupath.lib.analysis.features.ObjectMeasurements.Compartments;
import qupath.lib.analysis.features.ObjectMeasurements.Measurements;
import qupath.lib.analysis.features.ObjectMeasurements.ShapeFeatures;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.TransformedServerBuilder;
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
    private record Settings(ObjectType objectType, List<ShapeFeatures> shapeFeatures,
            List<Measurements> intensityStatistics, List<Compartments> compartments, List<String> channels, double downsample) {
        Settings {
            if (shapeFeatures.isEmpty() && intensityStatistics.isEmpty())
                throw new IllegalArgumentException("Select at least one shape feature or intensity statistic.");
            if (!Double.isFinite(downsample) || downsample < 1)
                throw new IllegalArgumentException("Downsample must be at least 1.");
            if (!intensityStatistics.isEmpty() && objectType != ObjectType.ANNOTATIONS && compartments.isEmpty())
                throw new IllegalArgumentException("Select at least one cell compartment for intensity measurements.");
        }
    }

    static Settings settings(JsonObject config) {
        return new Settings(choice(config, "objectType", ObjectType.CELLS),
                choices(config, "shapeFeatures", ShapeFeatures.class, List.of(ShapeFeatures.AREA, ShapeFeatures.LENGTH)),
                choices(config, "intensityStatistics", Measurements.class, List.of(Measurements.MEAN)),
                choices(config, "compartments", Compartments.class, List.of(Compartments.CELL, Compartments.NUCLEUS, Compartments.CYTOPLASM)),
                names(config, "channels"), java.util.Objects.requireNonNullElse(number(config, "downsample"), 1.0));
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old = settings(config);
        var type = combo(ObjectType.values(), old.objectType());
        var shape = new Checks<>(ShapeFeatures.values(), old.shapeFeatures(), feature ->
                feature == ShapeFeatures.LENGTH ? "Perimeter or length" : label(feature));
        var intensity = new Checks<>(Measurements.values(), old.intensityStatistics(), statistic ->
                statistic == Measurements.STD_DEV ? "Standard deviation" : label(statistic));
        var compartments = new Checks<>(Compartments.values(), old.compartments(), compartment ->
                compartment == Compartments.CELL ? "Whole cell" : label(compartment));
        compartments.disableProperty().bind(type.valueProperty().isEqualTo(ObjectType.ANNOTATIONS));
        var channels = WorkflowImageSettings.channels(old.channels(), sample.getServer());
        var downsample = numberField(old.downsample());
        return WorkflowImageSettings.show(owner, "Measure Objects", new VBox(10,
                field("Objects to measure", type), field("Shape features", shape), field("Intensity statistics", intensity),
                field("Cell compartments", compartments),
                field("Channels by exact name (one per line, empty measures all)", channels),
                field("Intensity downsample (1 uses full resolution)", downsample),
                note("Intensity uses the ROI for annotations and other detections without cell compartments.")), () -> {
            var scale = optionalNumber(downsample, "Downsample");
            return Workflow.JSON.toJsonTree(new Settings(type.getValue(), shape.values(), intensity.values(), compartments.values(),
                    WorkflowImageSettings.names(channels), scale == null ? 1 : scale)).getAsJsonObject();
        });
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        return WorkflowImageObjects.process(gui, project, entries, folder.resolve("measurements.json"), "measuring objects",
                cancelled, progress, data -> measure(data, settings, cancelled));
    }

    private static WorkflowImageObjects.Processed measure(ImageData<BufferedImage> data, Settings settings,
            BooleanSupplier cancelled) throws Exception {
        var objects = settings.objectType().objects(data.getHierarchy()).stream().filter(WorkflowObjectSettings::hasRoi).toList();
        var original = data.getServer();
        var image = settings.intensityStatistics().isEmpty() ? original : selectChannels(original, settings.channels());
        var shape = settings.shapeFeatures().toArray(ShapeFeatures[]::new);
        try {
            for (var object : objects) {
                WorkflowImageSettings.check(cancelled);
                if (shape.length > 0) ObjectMeasurements.addShapeMeasurements(object, original.getPixelCalibration(), shape);
                if (!settings.intensityStatistics().isEmpty())
                    ObjectMeasurements.addIntensityMeasurements(image, object, settings.downsample(),
                            settings.intensityStatistics(), settings.compartments());
            }
        } finally {
            if (image != original) image.close();
        }
        return new WorkflowImageObjects.Processed(!objects.isEmpty(), Map.of("measuredObjects", objects.size(),
                "objectType", settings.objectType(), "shapeFeatures", settings.shapeFeatures(),
                "intensityStatistics", settings.intensityStatistics(), "compartments", settings.compartments(),
                "channels", settings.intensityStatistics().isEmpty() ? List.of() :
                        image.getMetadata().getChannels().stream().map(channel -> channel.getName()).toList()));
    }

    private static ImageServer<BufferedImage> selectChannels(ImageServer<BufferedImage> source, List<String> selected) throws Exception {
        if (selected.isEmpty()) return source;
        var names = source.getMetadata().getChannels().stream().map(channel -> channel.getName()).toList();
        var indices = new int[selected.size()];
        for (int i = 0; i < indices.length; i++) {
            var name = selected.get(i);
            int index = names.indexOf(name);
            if (index < 0 || index != names.lastIndexOf(name))
                throw new IllegalArgumentException("Missing or ambiguous channel: " + name);
            indices[i] = index;
        }
        return new TransformedServerBuilder(source).extractChannels(indices).build();
    }

    private WorkflowMeasureObjects() {}
}
