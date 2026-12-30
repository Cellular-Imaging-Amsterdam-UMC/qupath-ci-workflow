package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

public final class WorkflowFilterObjects {
    private enum Action {
        LABEL, REMOVE;
        @Override public String toString() { return label(this); }
    }

    private enum ValueSource {
        MEASUREMENT("Named measurement"), AREA_MICRONS("ROI area (µm²)"), AREA_PIXELS("ROI area (px²)");
        private final String label;
        ValueSource(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private enum Region {
        ANY("Any location"), INSIDE("Centroid inside an annotation"), OUTSIDE("Centroid outside the annotations");
        private final String label;
        Region(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private record Settings(ObjectType objectType, String sourceClass, ValueSource valueSource, String measurement,
            Double minimum, Double maximum, Region region, String annotationClass, Action action, String labelClass) {
        void validate() {
            if (sourceClass.isEmpty() && !hasBounds() && region == Region.ANY)
                throw new IllegalArgumentException("Set a source class, a value limit, or an annotation location.");
            if (hasBounds() && valueSource == ValueSource.MEASUREMENT && measurement.isEmpty())
                throw new IllegalArgumentException("Enter the exact name of the measurement.");
            if (minimum != null && maximum != null && minimum > maximum)
                throw new IllegalArgumentException("Minimum must be less than or equal to maximum.");
            if (action == Action.LABEL && labelClass.isEmpty())
                throw new IllegalArgumentException("Enter a class for the matching objects.");
            if (action == Action.LABEL && !PathClass.fromString(labelClass).isValid())
                throw new IllegalArgumentException("Enter a valid QuPath class for the matching objects.");
        }

        boolean hasBounds() { return minimum != null || maximum != null; }
    }

    private record Area(PathObject object, PreparedGeometry geometry) {}
    private record Regions(STRtree index, Set<PathObject> objects) {
        Regions() { this(new STRtree(), new HashSet<>()); }
    }

    static void validate(JsonObject config) {
        settings(config).validate();
    }

    private static Settings settings(JsonObject config) {
        return new Settings(choice(config, "objectType", ObjectType.CELLS), text(config, "sourceClass", ""),
                choice(config, "valueSource", ValueSource.MEASUREMENT), text(config, "measurement", ""),
                number(config, "minimum"), number(config, "maximum"), choice(config, "region", Region.ANY),
                text(config, "annotationClass", ""), choice(config, "action", Action.LABEL), text(config, "labelClass", ""));
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old = settings(config);
        var type = combo(ObjectType.values(), old.objectType());
        var source = new TextField(old.sourceClass());
        var value = combo(ValueSource.values(), old.valueSource());
        var measurement = new TextField(old.measurement());
        measurement.disableProperty().bind(value.valueProperty().isNotEqualTo(ValueSource.MEASUREMENT));
        var minimum = numberField(old.minimum());
        var maximum = numberField(old.maximum());
        var min = field("Minimum (inclusive)", minimum);
        var max = field("Maximum (inclusive)", maximum);
        HBox.setHgrow(min, Priority.ALWAYS);
        HBox.setHgrow(max, Priority.ALWAYS);
        var region = combo(Region.values(), old.region());
        var annotation = new TextField(old.annotationClass());
        annotation.disableProperty().bind(region.valueProperty().isEqualTo(Region.ANY));
        var action = combo(Action.values(), old.action());
        var classification = new TextField(old.labelClass());
        classification.disableProperty().bind(action.valueProperty().isEqualTo(Action.REMOVE));
        return WorkflowImageSettings.show(owner, "Filter and Label Objects", new VBox(9,
                field("Objects to filter", type), field("Source class (optional, exact name)", source),
                field("Value to test when a limit is supplied", value), field("Measurement name (exact)", measurement),
                new HBox(10, min, max), field("Location rule", region),
                field("Reference annotation class (optional, exact name)", annotation),
                field("Action for matching objects", action), field("New class for matching objects", classification),
                note("All chosen rules must match. Objects with a missing measurement or reference annotation are skipped.")), () -> {
            var chosen = new Settings(type.getValue(), source.getText().strip(), value.getValue(), measurement.getText().strip(),
                    optionalNumber(minimum, "Minimum"), optionalNumber(maximum, "Maximum"), region.getValue(),
                    annotation.getText().strip(), action.getValue(), classification.getText().strip());
            chosen.validate();
            return Workflow.JSON.toJsonTree(chosen).getAsJsonObject();
        });
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = settings(config);
        settings.validate();
        return WorkflowImageObjects.process(gui, project, entries, folder.resolve("object-filter.json"), "filtering objects",
                cancelled, progress, data -> filter(data, settings, cancelled));
    }

    private static WorkflowImageObjects.Processed filter(ImageData<BufferedImage> data, Settings settings,
            BooleanSupplier cancelled) {
        var hierarchy = data.getHierarchy();
        var calibration = data.getServer().getPixelCalibration();
        var objects = settings.objectType().objects(hierarchy);
        var regions = settings.region() == Region.ANY ? Map.<ImagePlane, Regions>of()
                : regions(hierarchy.getAnnotationObjects(), settings.annotationClass(), cancelled);
        var matches = new ArrayList<PathObject>();
        int missing = 0;
        for (var object : objects) {
            WorkflowImageSettings.check(cancelled);
            if (!hasClass(object, settings.sourceClass())) continue;
            if (settings.hasBounds()) {
                double value = value(object, settings, calibration);
                if (!Double.isFinite(value)) {
                    if(settings.valueSource()==ValueSource.MEASUREMENT) RunStats.missingMeasurement();
                    missing++;
                    continue;
                }
                if ((settings.minimum() != null && value < settings.minimum())
                        || (settings.maximum() != null && value > settings.maximum())) continue;
            }
            if (settings.region() != Region.ANY) {
                var inside = inside(object, regions);
                if (inside == null) {
                    missing++;
                    continue;
                }
                if (inside != (settings.region() == Region.INSIDE)) continue;
            }
            matches.add(object);
        }
        WorkflowImageSettings.check(cancelled);
        int changed = 0;
        if (settings.action() == Action.REMOVE) {
            if (!matches.isEmpty()) hierarchy.removeObjects(matches, true);
            changed = matches.size();
        } else {
            var classification = PathClass.fromString(settings.labelClass());
            for (var match : matches) {
                WorkflowImageSettings.check(cancelled);
                if (!classification.equals(match.getPathClass())) {
                    match.setPathClass(classification);
                    changed++;
                }
            }
        }
        return new WorkflowImageObjects.Processed(changed > 0, Map.of(
                "examinedObjects", objects.size(), "matchedObjects", matches.size(),
                "changedObjects", changed, "skippedMissingData", missing, "action", settings.action()));
    }

    private static double value(PathObject object, Settings settings, PixelCalibration calibration) {
        if (settings.valueSource() == ValueSource.MEASUREMENT)
            return object.getMeasurementList().get(settings.measurement());
        if (!hasRoi(object) || !object.getROI().isArea()) return Double.NaN;
        if (settings.valueSource() == ValueSource.AREA_PIXELS) return object.getROI().getArea();
        return calibration.hasPixelSizeMicrons() ? object.getROI().getScaledArea(calibration) : Double.NaN;
    }

    private static Map<ImagePlane, Regions> regions(java.util.Collection<PathObject> annotations, String classification,
            BooleanSupplier cancelled) {
        var indexed = new LinkedHashMap<ImagePlane, Regions>();
        for (var annotation : annotations) {
            WorkflowImageSettings.check(cancelled);
            if (!hasClass(annotation, classification) || !hasRoi(annotation) || !annotation.getROI().isArea()) continue;
            var roi = annotation.getROI();
            var geometry = roi.getGeometry();
            var regions = indexed.computeIfAbsent(plane(roi), key -> new Regions());
            regions.objects().add(annotation);
            regions.index().insert(geometry.getEnvelopeInternal(), new Area(annotation, PreparedGeometryFactory.prepare(geometry)));
        }
        return indexed;
    }

    private static Boolean inside(PathObject object, Map<ImagePlane, Regions> indexed) {
        if (!hasRoi(object)) return null;
        var roi = object.getROI();
        var regions = indexed.get(plane(roi));
        if (regions == null || (regions.objects().size() == 1 && regions.objects().contains(object))) return null;
        double x = roi.getCentroidX();
        double y = roi.getCentroidY();
        if (!Double.isFinite(x) || !Double.isFinite(y)) return null;
        var point = new Coordinate(x, y);
        for (var item : regions.index().query(new Envelope(point))) {
            var area = (Area) item;
            if (area.object() != object && area.geometry().covers(area.geometry().getGeometry().getFactory().createPoint(point)))
                return true;
        }
        return false;
    }

    private WorkflowFilterObjects() {}
}
