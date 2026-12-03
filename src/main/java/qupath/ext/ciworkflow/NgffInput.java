
package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

final class NgffInput {
    static boolean restoreCalibration(Path directory, ImageData<?> data) throws IOException {
        var attributes = directory.resolve(".zattrs");
        var version3 = directory.resolve("zarr.json");
        if (!Files.isRegularFile(attributes) && !Files.isRegularFile(version3)) return false;
        try {
            var root = JsonParser.parseString(Files.readString(Files.isRegularFile(attributes) ? attributes : version3)).getAsJsonObject();
            if (root.has("attributes")) root = root.getAsJsonObject("attributes");
            if (root.has("ome")) root = root.getAsJsonObject("ome");
            var multiscales = root.getAsJsonArray("multiscales");
            if (multiscales == null || multiscales.isEmpty()) return false;
            var multiscale = multiscales.get(0).getAsJsonObject();
            var axes = multiscale.getAsJsonArray("axes");
            var datasets = multiscale.getAsJsonArray("datasets");
            if (axes == null || datasets == null || datasets.isEmpty()) return false;
            var dataset = datasets.get(0).getAsJsonObject();
            var server = data.getServer();
            var calibration = server.getPixelCalibration();
            var builder = new ImageServerMetadata.Builder(server.getMetadata());
            var x = scale(axes, multiscale, dataset, "x");
            var y = scale(axes, multiscale, dataset, "y");
            var z = scale(axes, multiscale, dataset, "z");
            var t = scale(axes, multiscale, dataset, "t");
            boolean changed = false;
            double width = x.value() * microns(x.unit());
            double height = y.value() * microns(y.unit());
            if (!calibration.hasPixelSizeMicrons() && positive(width) && positive(height)) {
                builder.pixelSizeMicrons(width, height);
                changed = true;
            }
            double spacing = z.value() * microns(z.unit());
            if (!calibration.hasZSpacingMicrons() && server.nZSlices() > 1 && positive(spacing)) {
                builder.zSpacingMicrons(spacing);
                changed = true;
            }
            double interval = t.value() * seconds(t.unit());
            if (server.nTimepoints() > 1 && positive(interval)
                    && (!Double.isFinite(calibration.getTimepoint(1)) || calibration.getTimepoint(1) <= calibration.getTimepoint(0))) {
                builder.timepoints(TimeUnit.SECONDS, IntStream.range(0, server.nTimepoints()).mapToDouble(i -> i * interval).toArray());
                changed = true;
            }
            if (changed) data.updateServerMetadata(builder.build());
            return WorkflowTiming.restore(directory, data) || changed;
        } catch (RuntimeException error) {
            throw new IOException("Could not read OME-Zarr axis calibration in " + directory, error);
        }
    }

    private record Axis(double value, String unit) {}

    private static Axis scale(JsonArray axes, JsonObject multiscale, JsonObject dataset, String name) {
        for (int i = 0; i < axes.size(); i++) {
            if (!axes.get(i).isJsonObject()) continue;
            var axis = axes.get(i).getAsJsonObject();
            if (!axis.has("name") || !axis.get("name").getAsString().equalsIgnoreCase(name) || !axis.has("unit")) continue;
            double group = factor(multiscale, i);
            double level = factor(dataset, i);
            double scale = Double.isNaN(group) ? level : Double.isNaN(level) ? group : group * level;
            return new Axis(scale, axis.get("unit").getAsString().toLowerCase(Locale.ROOT));
        }
        return new Axis(Double.NaN, "");
    }

    private static double factor(JsonObject object, int index) {
        var transforms = object.getAsJsonArray("coordinateTransformations");
        if (transforms != null) {
            for (var item : transforms) {
                var transform = item.getAsJsonObject();
                if (transform.has("type") && transform.get("type").getAsString().equals("scale"))
                    return transform.getAsJsonArray("scale").get(index).getAsDouble();
            }
        }
        return Double.NaN;
    }

    private static double microns(String unit) {
        return switch (unit) {
            case "micrometer", "micrometre", "µm", "μm", "um" -> 1;
            case "nanometer", "nanometre", "nm" -> 0.001;
            case "millimeter", "millimetre", "mm" -> 1000;
            case "meter", "metre", "m" -> 1e6;
            case "angstrom", "å" -> 0.0001;
            default -> Double.NaN;
        };
    }

    private static double seconds(String unit) {
        return switch (unit) {
            case "second", "s" -> 1;
            case "millisecond", "ms" -> 0.001;
            case "microsecond", "µs", "μs", "us" -> 1e-6;
            case "minute", "min" -> 60;
            case "hour", "h" -> 3600;
            default -> Double.NaN;
        };
    }

    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }
    private NgffInput() {}
}
