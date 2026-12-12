package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.interfaces.ROI;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

final class WorkflowObjectSettings {
    enum ObjectType {
        CELLS, DETECTIONS, ANNOTATIONS;

        Collection<PathObject> objects(PathObjectHierarchy hierarchy) {
            return switch (this) {
                case CELLS -> hierarchy.getCellObjects();
                case DETECTIONS -> hierarchy.getDetectionObjects();
                case ANNOTATIONS -> hierarchy.getAnnotationObjects();
            };
        }

        @Override public String toString() { return label(this); }
    }

    static List<PathObject> measurementObjects(PathObjectHierarchy hierarchy) {
        return java.util.stream.Stream.concat(hierarchy.getAnnotationObjects().stream(), hierarchy.getDetectionObjects().stream())
                .filter(WorkflowObjectSettings::hasRoi).toList();
    }

    static boolean flag(JsonObject settings, String key, boolean fallback) {
        var value = settings.get(key);
        if (value == null) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException(key + " must be true or false.");
        return value.getAsBoolean();
    }

    static boolean hasClass(PathObject object, String expected) {
        return expected.isEmpty() || expected.equals(Objects.toString(object.getPathClass(), ""));
    }

    static ImagePlane plane(ROI roi) {
        return ImagePlane.getPlane(roi.getZ(), roi.getT());
    }

    static boolean hasRoi(PathObject object) {
        return object.hasROI() && !object.getROI().isEmpty();
    }

    static String label(Enum<?> choice) {
        var text = choice.name().toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    static String text(JsonObject settings, String key, String fallback) {
        var value = settings.get(key);
        if (value == null) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException(key + " must be text.");
        return value.getAsString().strip();
    }

    static Double number(JsonObject settings, String key) {
        var value = settings.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || !Double.isFinite(value.getAsDouble()))
            throw new IllegalArgumentException(key + " must be a finite number.");
        return value.getAsDouble();
    }

    static List<String> names(JsonObject settings, String key) {
        var value = settings.get(key);
        if (value == null) return List.of();
        if (!value.isJsonArray()) throw new IllegalArgumentException(key + " must be a list of names.");
        var names = new ArrayList<String>();
        for (var item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString() || item.getAsString().isBlank())
                throw new IllegalArgumentException(key + " must contain non-empty names.");
            names.add(item.getAsString().strip());
        }
        return names.stream().distinct().toList();
    }

    static <E extends Enum<E>> E choice(JsonObject settings, String key, E fallback) {
        return option(fallback.getDeclaringClass(), key, text(settings, key, fallback.name()));
    }

    static <E extends Enum<E>> List<E> choices(JsonObject settings, String key, Class<E> type, List<E> fallback) {
        if (!settings.has(key)) return fallback;
        return names(settings, key).stream().map(value -> option(type, key, value)).toList();
    }

    private static <E extends Enum<E>> E option(Class<E> type, String key, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid " + key + ": " + value + ".");
        }
    }

    static <E> ComboBox<E> combo(E[] items, E value) {
        var box = new ComboBox<E>();
        box.getItems().setAll(items);
        box.setValue(value);
        box.setMaxWidth(Double.MAX_VALUE);
        return box;
    }

    static TextField numberField(Double value) {
        return new TextField(value == null ? "" : Double.toString(value));
    }

    static Double optionalNumber(TextField field, String label) {
        var value = field.getText().strip();
        if (value.isEmpty()) return null;
        try {
            double parsed = Double.parseDouble(value.replace(',', '.'));
            if (Double.isFinite(parsed)) return parsed;
        } catch (NumberFormatException ignored) {
            // Report the field name rather than the parser's internal message.
        }
        throw new IllegalArgumentException(label + " must be a finite number.");
    }

    static Label note(String text) {
        var label = new Label(text);
        label.setWrapText(true);
        label.setMinHeight(Region.USE_PREF_SIZE);
        return label;
    }

    static VBox field(String name, javafx.scene.Node input) {
        var label = note(name);
        label.setLabelFor(input);
        return new VBox(4, label, input);
    }

    static final class Checks<E extends Enum<E>> extends FlowPane {
        private final LinkedHashMap<E, CheckBox> controls = new LinkedHashMap<>();

        Checks(E[] options, Collection<E> selected, java.util.function.Function<E, String> labels) {
            super(12, 6);
            for (var option : options) {
                var box = new CheckBox(labels.apply(option));
                box.setSelected(selected.contains(option));
                controls.put(option, box);
                getChildren().add(box);
            }
        }

        List<E> values() {
            return controls.entrySet().stream().filter(entry -> entry.getValue().isSelected())
                    .map(java.util.Map.Entry::getKey).toList();
        }
    }

    private WorkflowObjectSettings() {}
}
