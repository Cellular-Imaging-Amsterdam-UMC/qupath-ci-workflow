package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.STRtree;
import qupath.lib.analysis.DistanceTools;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjectTools;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

public final class WorkflowSpatialMeasurements {
    private enum Mode {
        ANNOTATION_BOUNDARY("Distance to annotation boundary"),
        SIGNED_ANNOTATION_BOUNDARY("Signed distance to annotation boundary"),
        NEAREST_DETECTION("Distance to nearest other detection");

        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record Settings(ObjectType objectType, String sourceClass, Mode mode, String targetClass, String measurementName) {
        Settings {
            if (measurementName.isBlank()) throw new IllegalArgumentException("Enter a name for the distance measurement.");
        }
    }

    private record Site(PathObject object, Coordinate point) {}

    static Settings settings(JsonObject config) {
        return new Settings(choice(config, "objectType", ObjectType.CELLS), text(config, "sourceClass", ""),
                choice(config, "mode", Mode.ANNOTATION_BOUNDARY), text(config, "targetClass", ""),
                text(config, "measurementName", "Workflow distance"));
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old = settings(config);
        var type = combo(ObjectType.values(), old.objectType());
        var source = new TextField(old.sourceClass());
        var mode = combo(Mode.values(), old.mode());
        var target = new TextField(old.targetClass());
        var name = new TextField(old.measurementName());
        return WorkflowImageSettings.show(owner, "Spatial Measurements", new VBox(10,
                field("Objects to measure", type), field("Source class (optional, exact name)", source),
                field("Distance to measure", mode), field("Target class (optional, exact name)", target),
                field("Measurement name", name),
                note("Distances are measured in 2D between objects on the same Z slice and time point. "
                        + "Signed distances are negative inside the annotation. The measurement name gets a µm or px suffix.")),
                () -> Workflow.JSON.toJsonTree(new Settings(type.getValue(), source.getText().strip(),
                        mode.getValue(), target.getText().strip(), name.getText().strip())).getAsJsonObject());
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        return WorkflowImageObjects.process(gui, project, entries, folder.resolve("spatial-measurements.json"),
                "measuring distances", cancelled, progress, data -> measure(data, settings, cancelled));
    }

    private static WorkflowImageObjects.Processed measure(ImageData<BufferedImage> data, Settings settings,
            BooleanSupplier cancelled) {
        var hierarchy = data.getHierarchy();
        var calibration = data.getServer().getPixelCalibration();
        boolean microns = calibration.hasPixelSizeMicrons();
        double x = microns ? calibration.getPixelWidthMicrons() : 1;
        double y = microns ? calibration.getPixelHeightMicrons() : 1;
        var unit = microns ? "µm" : "px";
        var name = settings.measurementName() + " (" + unit + ")";
        var sources = settings.objectType().objects(hierarchy).stream().filter(WorkflowObjectSettings::hasRoi)
                .filter(object -> hasClass(object, settings.sourceClass())).toList();
        boolean nearest = settings.mode() == Mode.NEAREST_DETECTION;
        var targets = (nearest ? hierarchy.getDetectionObjects() : hierarchy.getAnnotationObjects()).stream()
                .filter(WorkflowObjectSettings::hasRoi).filter(object -> nearest || object.getROI().isArea())
                .filter(object -> hasClass(object, settings.targetClass())).toList();

        boolean changed = false;
        for (var object : sources) {
            WorkflowImageSettings.check(cancelled);
            try (var values = object.getMeasurementList()) {
                if (values.containsKey(name)) {
                    values.remove(name);
                    changed = true;
                }
            }
        }
        if (nearest) {
            measureNearest(sources, targets, x, y, name, cancelled);
        } else if (!sources.isEmpty() && !targets.isEmpty()) {
            var indexedTargets = byPlane(targets);
            for (var group : byPlane(sources).entrySet()) {
                WorkflowImageSettings.check(cancelled);
                var planeTargets = indexedTargets.get(group.getKey());
                if (planeTargets != null)
                    DistanceTools.centroidToBoundsDistance2D(group.getValue(), planeTargets, x, y, name, true);
            }
        }

        int measured = 0;
        for (var object : sources) {
            WorkflowImageSettings.check(cancelled);
            try (var values = object.getMeasurementList()) {
                if (!values.containsKey(name)) continue;
                double value = values.get(name);
                if (!Double.isFinite(value)) {
                    values.remove(name);
                    continue;
                }
                if (settings.mode() == Mode.ANNOTATION_BOUNDARY) values.put(name, Math.abs(value));
                measured++;
            }
        }
        return new WorkflowImageObjects.Processed(changed || measured > 0, Map.of(
                "sourceObjects", sources.size(), "targetObjects", targets.size(), "measuredObjects", measured,
                "withoutTarget", sources.size() - measured, "mode", settings.mode(), "measurement", name, "unit", unit));
    }

    private static Map<ImagePlane, List<PathObject>> byPlane(List<PathObject> objects) {
        var groups = new LinkedHashMap<ImagePlane, List<PathObject>>();
        for (var object : objects)
            groups.computeIfAbsent(plane(object.getROI()), key -> new ArrayList<>()).add(object);
        return groups;
    }

    private static void measureNearest(List<PathObject> sources, List<PathObject> targets, double x, double y, String name,
            BooleanSupplier cancelled) {
        var indexes = new LinkedHashMap<ImagePlane, STRtree>();
        for (var object : targets) {
            WorkflowImageSettings.check(cancelled);
            var point = centroid(object, x, y);
            if (point == null) continue;
            indexes.computeIfAbsent(plane(object.getROI()), key -> new STRtree())
                    .insert(new Envelope(point), new Site(object, point));
        }
        for (var source : sources) {
            WorkflowImageSettings.check(cancelled);
            var index = indexes.get(plane(source.getROI()));
            if (index == null) continue;
            var point = centroid(source, x, y);
            if (point == null) continue;
            var site = new Site(source, point);
            // Ask for two candidates so the source can be excluded even at coincident coordinates.
            var nearest = index.nearestNeighbour(new Envelope(point), site, (a, b) -> {
                var first = (Site) a.getItem();
                var second = (Site) b.getItem();
                return first.point().distance(second.point());
            }, 2);
            double best = Double.POSITIVE_INFINITY;
            for (var candidate : nearest) {
                var target = (Site) candidate;
                if (target.object() != source) best = Math.min(best, point.distance(target.point()));
            }
            if (Double.isFinite(best)) {
                try (var values = source.getMeasurementList()) {
                    values.put(name, best);
                }
            }
        }
    }

    private static Coordinate centroid(PathObject object, double x, double y) {
        var roi = PathObjectTools.getROI(object, true);
        double px = roi.getCentroidX() * x;
        double py = roi.getCentroidY() * y;
        return Double.isFinite(px) && Double.isFinite(py) ? new Coordinate(px, py) : null;
    }

    private WorkflowSpatialMeasurements() {}
}
