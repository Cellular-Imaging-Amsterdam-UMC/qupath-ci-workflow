package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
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

public final class WorkflowExtraMeasurements {
    private enum Mode {
        ANNOTATION_BOUNDARY("Distance to annotation boundary"),
        SIGNED_ANNOTATION_BOUNDARY("Signed distance to annotation boundary"),
        NEAREST_DETECTION("Distance to nearest other detection");

        private final String label;
        Mode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    record Settings(boolean shape, boolean intensity, boolean spatial, double radius, boolean colocalization,
            boolean relationships, boolean distance, ObjectType objectType, String sourceClass, Mode mode,
            String targetClass, String measurementName, ObjectAssignment.Options assignment) {
        Settings {
            if (!shape && !intensity && !spatial && !colocalization && !relationships && !distance && !assignment.enabled())
                throw new IllegalArgumentException("Select at least one group of measurements.");
            if (spatial && (!Double.isFinite(radius) || radius <= 0))
                throw new IllegalArgumentException("Enter a positive neighbor radius in µm.");
            if (distance && measurementName.isBlank())
                throw new IllegalArgumentException("Enter a name for the distance measurement.");
        }
    }

    private record Site(PathObject object, Coordinate point) {}

    static Settings settings(JsonObject config) {
        boolean legacy = !config.has("distance") && (config.has("mode") || config.has("measurementName")
                || config.has("targetClass") || config.has("sourceClass") || config.has("objectType"));
        var assignment=ObjectAssignment.read(config);
        boolean defaults=!legacy && !assignment.enabled();
        return new Settings(flag(config, "shape", defaults), flag(config, "intensity", defaults),
                flag(config, "spatial", false), java.util.Objects.requireNonNullElse(number(config, "radius"), 50.0),
                flag(config, "colocalization", false), flag(config, "relationships", false), flag(config, "distance", legacy),
                choice(config, "objectType", ObjectType.CELLS), text(config, "sourceClass", ""),
                choice(config, "mode", Mode.ANNOTATION_BOUNDARY), text(config, "targetClass", ""),
                text(config, "measurementName", "Workflow distance"),assignment);
    }

    private static CheckBox option(String label, boolean selected, String description) {
        var control = new CheckBox(label);
        control.setSelected(selected);
        control.setTooltip(new javafx.scene.control.Tooltip(description));
        return control;
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old = settings(config);
        var shape = option("Shape, position and bounding box", old.shape(),
                "Pixel count, centroid, bounds, convex and filled area, ellipse axes, orientation and Crofton perimeter.");
        var intensity = option("Integrated intensity, percentiles, MAD and CV", old.intensity(),
                "Sample count, sum, P10, P25, P75, P90, median absolute deviation and coefficient of variation on every channel.");
        var colocalization = option("Colocalization · Pearson and Manders", old.colocalization(),
                "Compare each channel pair using Pearson correlation and directional Manders coefficients with Otsu thresholds.");
        var relationships = option("Object overlaps and spot counts", old.relationships(),
                "Measure the largest overlap with another object type and count spots assigned by overlap.");
        var spatial = option("Spatial neighbors and shared boundaries", old.spatial(),
                "Measure neighbors of the same type on each image plane. Requires calibrated X and Y pixel sizes.");
        var radius = numberField(old.radius());
        var radiusField = field("Neighbor radius (µm)", radius);
        radiusField.disableProperty().bind(spatial.selectedProperty().not());
        var distance = option("Distance to a class or annotation", old.distance(),
                "Measure distances to an annotation boundary or to the nearest other detection.");
        var type = combo(ObjectType.values(), old.objectType());
        var source = new TextField(old.sourceClass());
        var mode = combo(Mode.values(), old.mode());
        var target = new TextField(old.targetClass());
        var name = new TextField(old.measurementName());
        var details = new VBox(7, field("Objects", type), field("Source class (optional)", source),
                field("Distance", mode), field("Target class (optional)", target), field("Measurement name", name));
        details.visibleProperty().bind(distance.selectedProperty());
        details.managedProperty().bind(details.visibleProperty());
        var assignment = new ObjectAssignment.Form(config,old.assignment());
        var form = new VBox(10, assignment.body, shape, intensity, colocalization, relationships, spatial, radiusField, distance, details);
        var scroll = new javafx.scene.control.ScrollPane(form);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(455);
        scroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        form.setPadding(new javafx.geometry.Insets(8));
        return WorkflowImageSettings.show(owner, "Extra Measurements", new VBox(scroll), () -> {
            Double value = spatial.isSelected() ? optionalNumber(radius, "Neighbor radius") : Double.valueOf(old.radius());
            return Workflow.JSON.toJsonTree(new Settings(shape.isSelected(), intensity.isSelected(), spatial.isSelected(),
                    value == null ? 0 : value, colocalization.isSelected(), relationships.isSelected(), distance.isSelected(),
                    type.getValue(), source.getText().strip(), mode.getValue(), target.getText().strip(),
                    name.getText().strip(),assignment.value())).getAsJsonObject();
        });
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        var counts=new ArrayList<ObjectAssignment.Counts>();
        var output=WorkflowImageObjects.process(gui, project, entries, folder.resolve("extra-measurements.json"),
                "adding extra measurements", cancelled, progress, data -> {
                    var metrics = new LinkedHashMap<String, Object>();
                    int count = 0;
                    if (settings.shape() || settings.intensity() || settings.colocalization()
                            || settings.spatial() || settings.relationships()) {
                        count = ExtraFeatures.measure(data, settings, cancelled);
                        metrics.put("featureObjects", count);
                    }
                    boolean changed = count > 0;
                    if (settings.distance()) {
                        var distances = measureDistances(data, settings, cancelled);
                        metrics.putAll(distances.details());
                        changed |= distances.changed();
                    }
                    if(settings.assignment().enabled()){
                        var result=ObjectAssignment.measure(data.getHierarchy(),settings.assignment(),cancelled);
                        counts.add(result);
                        metrics.put("assignment",result);
                        changed |= result.targets()>0 || result.detections()>0;
                    }
                    return new WorkflowImageObjects.Processed(changed, metrics);
                });
        if(settings.assignment().enabled())AssignmentReport.write(folder,entries,counts,settings.assignment());
        return output;
    }

    private static WorkflowImageObjects.Processed measureDistances(ImageData<BufferedImage> data, Settings settings,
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

    private WorkflowExtraMeasurements() {}
}
