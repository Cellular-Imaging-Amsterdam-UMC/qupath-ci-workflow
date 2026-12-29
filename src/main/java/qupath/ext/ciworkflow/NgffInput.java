
package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageChannel;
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
            JsonElement omero = root.get("omero");
            if (root.has("ome")) root = root.getAsJsonObject("ome");
            boolean channels = restoreChannels(root.has("omero") ? root.get("omero") : omero, data);
            var multiscales = root.getAsJsonArray("multiscales");
            if (multiscales == null || multiscales.isEmpty()) return channels;
            var multiscale = multiscales.get(0).getAsJsonObject();
            var axes = multiscale.getAsJsonArray("axes");
            var datasets = multiscale.getAsJsonArray("datasets");
            if (axes == null || datasets == null || datasets.isEmpty()) return channels;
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
            return WorkflowTiming.restore(directory, data) || changed || channels;
        } catch (RuntimeException error) {
            throw new IOException("Could not read OME-Zarr axis calibration in " + directory, error);
        }
    }

    /** Bio-Formats can open the pixels while dropping NGFF display channels. Keep native RGB and real OME names. */
    private static boolean restoreChannels(JsonElement omero, ImageData<?> data) {
        var server = data.getServer();
        if (server.isRGB() || !(omero instanceof JsonObject settings)
                || !(settings.get("channels") instanceof JsonArray descriptors)
                || descriptors.size() != server.nChannels()) return false;
        var channels = new java.util.ArrayList<>(server.getMetadata().getChannels());
        boolean changed = false;
        for (int i = 0; i < descriptors.size(); i++) {
            if (!(descriptors.get(i) instanceof JsonObject info)) continue;
            var channel = channels.get(i);
            String name = channel.getName();
            if ((name.isBlank() || name.matches("(?i)channel ?[0-9]+")) &&
                    info.get("label") instanceof JsonPrimitive p && p.isString() && !p.getAsString().isBlank())
                name = p.getAsString().strip();
            var color = channel.getColor();
            if (info.get("color") instanceof JsonPrimitive p && p.isString() && p.getAsString().matches("#?[0-9a-fA-F]{6}"))
                color = Integer.parseInt(p.getAsString().replace("#",""),16);
            var fixed = ImageChannel.getInstance(name,color);
            if (!fixed.equals(channel)) {
                channels.set(i,fixed);
                changed = true;
            }
        }
        if (changed) data.updateServerMetadata(new ImageServerMetadata.Builder(server.getMetadata()).channels(channels).build());
        return changed;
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
