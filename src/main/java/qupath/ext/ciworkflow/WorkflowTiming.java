package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

/** Preserve explicit T coordinates when a processing backend writes an affine time axis. */
final class WorkflowTiming {
    private static final String FILE = "ci-timepoints.json";
    private record Coordinates(TimeUnit unit, double[] timepoints) {}

    static void write(Path zarr, PixelCalibration calibration, int expected) throws IOException {
        var times = coordinates(calibration, expected);
        if (times != null) Files.writeString(zarr.resolve(FILE), Workflow.JSON.toJson(times));
    }

    static boolean restore(Path zarr, ImageData<?> data) throws IOException {
        var path = zarr.resolve(FILE);
        if (!Files.isRegularFile(path)) return false;
        try {
            var coordinates = Workflow.JSON.fromJson(JsonParser.parseString(Files.readString(path)), Coordinates.class);
            if (coordinates == null || coordinates.unit() == null || coordinates.timepoints() == null
                    || coordinates.timepoints().length != data.getServer().nTimepoints()
                    || Arrays.stream(coordinates.timepoints()).anyMatch(value -> !Double.isFinite(value)))
                throw new IOException("Time coordinates do not match the image: " + path);
            return apply(data, coordinates);
        } catch (RuntimeException error) { throw new IOException("Invalid time coordinates in " + path, error); }
    }

    static boolean followsInputOrder(Workflow.Kind kind) {
        return kind == Workflow.Kind.DRIFT_CORRECTION || kind == Workflow.Kind.DENOISE || kind == Workflow.Kind.DECONVOLVE || kind == Workflow.Kind.UNMIX;
    }

    static void copyToOutputs(Workflow.Kind kind, List<ProjectImageEntry<BufferedImage>> inputs,
                              List<ProjectImageEntry<BufferedImage>> outputs, JsonObject settings, Path folder) throws IOException {
        if (!followsInputOrder(kind) || inputs.size() != outputs.size()) return;
        for (int i = 0; i < inputs.size(); i++) {
            var input = inputs.get(i);
            var output = outputs.get(i);
            if (input == output || input.getID().equals(output.getID())) continue;
            var inputData = input.readImageData();
            try (var source = inputData.getServer()) {
                var coordinates = coordinates(source.getPixelCalibration(), source.nTimepoints());
                if (kind == Workflow.Kind.DECONVOLVE && coordinates != null) coordinates = subset(coordinates, settings);
                try {
                    var uris = output.getURIs();
                    if (uris.size()==1 && "file".equalsIgnoreCase(uris.iterator().next().getScheme())) {
                        var store = Path.of(uris.iterator().next()).toRealPath();
                        if (store.startsWith(folder.toRealPath()) && Files.isDirectory(store) && store.toString().endsWith(".zarr")) {
                            if (kind == Workflow.Kind.UNMIX) WorkflowAcquisition.copy(source, store);
                            if (coordinates != null) Files.writeString(store.resolve(FILE), Workflow.JSON.toJson(coordinates));
                        }
                    }
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(WorkflowTiming.class).warn("Optional OME metadata transfer failed",e);
                }
                if (coordinates != null) {
                    var target = output.readImageData();
                    try (var server = target.getServer()) {
                        if (coordinates.timepoints().length == server.nTimepoints() && apply(target, coordinates))
                            output.saveImageData(target);
                    }
                }
            } catch (IOException error) { throw error; }
            catch (Exception error) { throw new IOException("Could not transfer time coordinates from " + input.getImageName(), error); }
            input.getMetadata().forEach((key, value) -> {
                if (isInheritedMetadata(key)) output.getMetadata().putIfAbsent(key, value);
            });
        }
    }

    static boolean isInheritedMetadata(String key) { return key.equals(ImageGroups.KEY) || key.startsWith("HCS ") || key.startsWith("Incucyte "); }

    private static Coordinates subset(Coordinates coordinates, JsonObject settings) {
        int start = settings.has("timeStart") ? Math.max(0, settings.get("timeStart").getAsInt() - 1) : 0;
        int stop = settings.has("timeStop") ? settings.get("timeStop").getAsInt() : 0;
        int step = settings.has("timeStep") ? Math.max(1, settings.get("timeStep").getAsInt()) : 1;
        var times = coordinates.timepoints();
        int end = stop <= 0 ? times.length : Math.min(stop, times.length);
        return new Coordinates(coordinates.unit(), IntStream.range(start, end).filter(index -> (index - start) % step == 0)
                .mapToDouble(index -> times[index]).toArray());
    }

    private static Coordinates coordinates(PixelCalibration calibration, int count) {
        if (count < 2 || calibration.nTimepoints() != count) return null;
        var values = IntStream.range(0, count).mapToDouble(calibration::getTimepoint).toArray();
        return Arrays.stream(values).allMatch(Double::isFinite) ? new Coordinates(calibration.getTimeUnit(), values) : null;
    }

    private static boolean apply(ImageData<?> data, Coordinates coordinates) {
        var calibration = data.getServer().getPixelCalibration();
        if (calibration.getTimeUnit() == coordinates.unit()
                && Arrays.equals(coordinates.timepoints(), IntStream.range(0, calibration.nTimepoints()).mapToDouble(calibration::getTimepoint).toArray()))
            return false;
        data.updateServerMetadata(new ImageServerMetadata.Builder(data.getServerMetadata())
                .timepoints(coordinates.unit(), coordinates.timepoints()).build());
        return true;
    }

    private WorkflowTiming() {}
}
