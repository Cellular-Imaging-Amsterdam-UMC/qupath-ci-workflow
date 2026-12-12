package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.awt.common.BufferedImageTools;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathCellObject;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.interfaces.ROI;

import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowImageSettings.check;

/** Pass full-resolution ROI masks and original channel samples to the bundled measurement worker. */
final class ExtraFeatures {
    private record Mask(int index, String type, int x, int y, int width, int height, int z, int t,
                        boolean points, boolean nucleus, long offset, Double pointX, Double pointY) {}

    static int measure(ImageData<BufferedImage> data, WorkflowExtraMeasurements.Settings settings,
                       BooleanSupplier cancelled) throws Exception {
        var server = data.getServer();
        var calibration = server.getPixelCalibration();
        boolean calibrated = calibration.hasPixelSizeMicrons() && calibration.getPixelWidthMicrons() > 0
                && calibration.getPixelHeightMicrons() > 0;
        if (settings.spatial() && !calibrated)
            throw new IllegalArgumentException("Spatial measurements require positive X and Y pixel sizes in µm. Add Calibration first.");
        if (settings.colocalization() && server.nChannels() < 2)
            throw new IllegalArgumentException("Colocalization requires at least two channels.");
        var objects = WorkflowObjectSettings.measurementObjects(data.getHierarchy());
        if (objects.isEmpty()) return 0;
        var work = Files.createTempDirectory("ci-extra-measurements-");
        try {
            var request = new JsonObject();
            request.add("options", Workflow.JSON.toJsonTree(settings));
            if (calibrated) {
                request.addProperty("sx", calibration.getPixelWidthMicrons());
                request.addProperty("sy", calibration.getPixelHeightMicrons());
            }
            if (Double.isFinite(calibration.getZSpacingMicrons()) && calibration.getZSpacingMicrons() > 0)
                request.addProperty("sz", calibration.getZSpacingMicrons());
            var channels = new ArrayList<String>();
            var names = server.getMetadata().getChannels().stream().map(c -> c.getName()).toList();
            for (int i = 0; i < names.size(); i++) {
                String name = names.get(i);
                channels.add(names.indexOf(name) == names.lastIndexOf(name) ? name : name + " [" + (i + 1) + "]");
            }
            request.add("channels", Workflow.JSON.toJsonTree(channels));
            boolean pixels = settings.intensity() || settings.colocalization();
            var masks = new ArrayList<Mask>();
            try (var file = Files.newOutputStream(work.resolve("pixels.bin"));
                 var out = new DataOutputStream(new BufferedOutputStream(file))) {
                long offset = 0;
                for (int i = 0; i < objects.size(); i++) {
                    check(cancelled);
                    var object = objects.get(i);
                    var roi = object.getROI();
                    if (!roi.isArea() && !roi.isPoint()) continue;
                    int x = Math.max(0, (int)Math.floor(roi.getBoundsX()));
                    int y = Math.max(0, (int)Math.floor(roi.getBoundsY()));
                    int width = Math.min(server.getWidth(), (int)Math.ceil(roi.getBoundsX() + roi.getBoundsWidth())
                            + (roi.isPoint() ? 1 : 0)) - x;
                    int height = Math.min(server.getHeight(), (int)Math.ceil(roi.getBoundsY() + roi.getBoundsHeight())
                            + (roi.isPoint() ? 1 : 0)) - y;
                    if (width <= 0 || height <= 0) continue;
                    var requestRegion = RegionRequest.createInstance(server.getPath(), 1, x, y, width, height, roi.getZ(), roi.getT());
                    ROI nucleus = object instanceof PathCellObject cell ? cell.getNucleusROI() : null;
                    masks.add(new Mask(i, type(object), x, y, width, height, roi.getZ(), roi.getT(), roi.isPoint(),
                            nucleus != null, offset, roi.isPoint() ? roi.getCentroidX() : null,
                            roi.isPoint() ? roi.getCentroidY() : null));
                    writeMask(out, roi, requestRegion);
                    if (nucleus != null) writeMask(out, nucleus, requestRegion);
                    if (pixels) writeSamples(out, server, requestRegion, cancelled);
                    offset += (long)width * height * ((nucleus == null ? 1 : 2) + (pixels ? 8L * server.nChannels() : 0));
                }
            }
            if (masks.isEmpty()) return 0;
            request.add("masks", Workflow.JSON.toJsonTree(masks));
            if (settings.colocalization()) {
                var samples = new JsonObject();
                for (int t : masks.stream().map(Mask::t).distinct().toList()) {
                    try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(work.resolve("sample-" + t))))) {
                        writeSample(out, server, t, cancelled);
                    }
                    samples.addProperty(Integer.toString(t), "sample-" + t);
                }
                request.add("samples", samples);
            }
            Files.writeString(work.resolve("request.json"), Workflow.JSON.toJson(request));
            runWorker(work, cancelled);
            try (var lines = Files.newBufferedReader(work.resolve("measurements.jsonl"))) {
                for (var mask : masks) {
                    check(cancelled);
                    var line = lines.readLine();
                    if (line == null) throw new IOException("Incomplete extra measurements.");
                    var result = JsonParser.parseString(line).getAsJsonObject();
                    if (result.get("index").getAsInt() != mask.index()) throw new IOException("Unexpected measurement order.");
                    try (var list = objects.get(mask.index()).getMeasurementList()) {
                        for (var value : result.getAsJsonObject("values").entrySet()) {
                            var key = "Extra: " + value.getKey();
                            if (value.getValue().isJsonNull()) list.remove(key);
                            else list.put(key, value.getValue().getAsDouble());
                        }
                    }
                }
            }
            return masks.size();
        } finally {
            try (var paths = Files.newDirectoryStream(work)) {
                for (var path : paths) Files.deleteIfExists(path);
            }
            Files.deleteIfExists(work);
        }
    }

    private static String type(PathObject object) {
        if (object.isCell()) return "Cell";
        if (object.isAnnotation()) return "Annotation";
        String label = Objects.toString(object.getPathClass(), "");
        if (object.getROI().isPoint() || label.equalsIgnoreCase("Foci") || label.equalsIgnoreCase("Spots")) return "Spot";
        return "Detection";
    }

    private static void writeMask(DataOutputStream out, ROI roi, RegionRequest request) throws IOException {
        int width = request.getWidth(), height = request.getHeight();
        var image = roi.isPoint() ? new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY)
                : BufferedImageTools.createROIMask(width, height, roi, request);
        var raster = image.getRaster();
        if (roi.isPoint()) {
            for (var point : roi.getAllPoints()) {
                int x = (int)Math.floor(point.getX()) - request.getX();
                int y = (int)Math.floor(point.getY()) - request.getY();
                if (x >= 0 && x < width && y >= 0 && y < height) raster.setSample(x, y, 0, 1);
            }
        }
        var row = new int[width];
        for (int y = 0; y < height; y++) {
            raster.getSamples(0, y, width, 1, 0, row);
            for (int value : row) out.writeByte(value == 0 ? 0 : 1);
        }
    }

    private static void writeSamples(DataOutputStream out, ImageServer<BufferedImage> server, RegionRequest request,
                                     BooleanSupplier cancelled) throws IOException {
        var row = new double[Math.multiplyExact(request.getWidth(), server.nChannels())];
        int stripe = Math.max(1, 1_048_576 / row.length);
        for (int y = 0; y < request.getHeight(); y += stripe) {
            check(cancelled);
            var part = RegionRequest.createInstance(server.getPath(), 1, request.getX(), request.getY() + y,
                    request.getWidth(), Math.min(stripe, request.getHeight() - y), request.getZ(), request.getT());
            var raster = server.readRegion(part).getRaster();
            for (int j = 0; j < part.getHeight(); j++) {
                raster.getPixels(0, j, request.getWidth(), 1, row);
                for (double value : row) out.writeDouble(value);
            }
        }
    }

    // Sample all Z planes of this time point with the same bounded stride as CI Segmentation.
    private static void writeSample(DataOutputStream out, ImageServer<BufferedImage> server, int t,
                                    BooleanSupplier cancelled) throws IOException {
        int width = server.getWidth(), height = server.getHeight(), depth = server.nZSlices();
        int step = 1;
        while ((long)Math.ceilDiv(width, step) * Math.ceilDiv(height, step) * Math.ceilDiv(depth, step) > 1_048_576)
            step++;
        for (int z = 0; z < depth; z += step) {
            for (int y = 0; y < height; y += 512) {
                for (int x = 0; x < width; x += 512) {
                    check(cancelled);
                    int w = Math.min(512, width - x), h = Math.min(512, height - y);
                    var request = RegionRequest.createInstance(server.getPath(), 1, x, y, w, h, z, t);
                    var raster = server.readRegion(request).getRaster();
                    for (int j = Math.floorMod(-y, step); j < h; j += step) {
                        for (int i = Math.floorMod(-x, step); i < w; i += step) {
                            for (int c = 0; c < server.nChannels(); c++) out.writeDouble(raster.getSampleDouble(i, j, c));
                        }
                    }
                }
            }
        }
    }

    private static void runWorker(Path work, BooleanSupplier cancelled) throws Exception {
        var script = work.resolve("extra_measurements.py");
        try (var input = ExtraFeatures.class.getResourceAsStream("extra_measurements.py")) {
            Files.copy(Objects.requireNonNull(input), script);
        }
        var python = System.getenv("QUPATH_FULL_PYTHON");
        if (python == null || python.isBlank()) python = "python";
        var log = work.resolve("worker.log");
        var builder = new ProcessBuilder(python, "-B", script.toString()).directory(work.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("PYTHONUTF8", "1");
        Process process;
        try {
            process = builder.start();
        } catch (IOException error) {
            throw new IOException("Cannot start Python for Extra Measurements. Set QUPATH_FULL_PYTHON to a Python executable.", error);
        }
        try {
            while (!process.waitFor(150, TimeUnit.MILLISECONDS)) check(cancelled);
            if (process.exitValue() != 0) {
                var message = Files.readString(log).strip();
                throw new IOException("Extra Measurements failed. " + message.substring(message.lastIndexOf('\n') + 1));
            }
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    private ExtraFeatures() {}
}
