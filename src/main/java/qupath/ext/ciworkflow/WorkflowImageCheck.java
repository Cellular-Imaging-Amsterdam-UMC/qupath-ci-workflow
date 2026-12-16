
package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Checks source metadata and samples raw pixels without changing the project. */
public final class WorkflowImageCheck {
    private enum Action { CONTINUE, SKIP, STOP }
    private record Settings(boolean calibration, List<String> channels, boolean saturation,
                            double maxPercent, Double ceiling, Action onFailure) {
        Settings {
            channels = channels == null ? List.of() : List.copyOf(channels);
            if (!Double.isFinite(maxPercent) || maxPercent < 0 || maxPercent > 100)
                throw new IllegalArgumentException("Maximum saturation must be between 0 and 100%.");
            if (ceiling != null && !Double.isFinite(ceiling))
                throw new IllegalArgumentException("Enter a finite saturation intensity.");
            Objects.requireNonNull(onFailure, "Choose how to handle a failed check.");
            if (!calibration && channels.isEmpty() && !saturation)
                throw new IllegalArgumentException("Select at least one image check.");
        }
    }

    private static final Settings DEFAULT = new Settings(true, List.of(), true, 1, null, Action.STOP);

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject config) {
        var settings = config.isEmpty() ? DEFAULT : Workflow.JSON.fromJson(config, Settings.class);
        var calibration = new CheckBox("Require a valid XY calibration in µm");
        calibration.setSelected(settings.calibration());
        var channels = WorkflowImageSettings.channels(settings.channels(), image.getServer());
        var saturation = new CheckBox("Check for saturated pixels");
        saturation.setSelected(settings.saturation());
        var max = new TextField(Double.toString(settings.maxPercent()));
        max.disableProperty().bind(saturation.selectedProperty().not());
        var ceiling = new TextField(settings.ceiling() == null ? "" : settings.ceiling().toString());
        ceiling.setPromptText("Automatic for integer images");
        ceiling.disableProperty().bind(saturation.selectedProperty().not());
        var action = new ComboBox<String>();
        action.getItems().addAll("Continue and report", "Skip this image", "Stop workflow");
        action.getSelectionModel().select(settings.onFailure().ordinal());
        var details = new Label("Saturation is estimated from raw pixel samples. Set the ceiling yourself for floating-point images or data stored at a higher bit depth.");
        details.setWrapText(true);
        details.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        return WorkflowImageSettings.show(owner, "Image Quality Check", new VBox(9, calibration,
                new Label("Required channels (one name per line)"), channels, saturation,
                new Label("Maximum saturated pixels per checked channel (%)"), max,
                new Label("Saturation intensity"), ceiling, details, new Label("When a check fails"), action), () ->
                Workflow.JSON.toJsonTree(new Settings(calibration.isSelected(), WorkflowImageSettings.names(channels),
                        saturation.isSelected(), saturation.isSelected() ? Double.parseDouble(max.getText().strip()) : 0,
                        ceiling.getText().isBlank() || !saturation.isSelected() ? null : Double.parseDouble(ceiling.getText().strip()),
                        Action.values()[action.getSelectionModel().getSelectedIndex()])).getAsJsonObject());
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = Workflow.JSON.fromJson(config, Settings.class);
        var accepted = new ArrayList<ProjectImageEntry<BufferedImage>>();
        var report = new ArrayList<Map<String, Object>>();
        try {
            for (int i = 0; i < entries.size(); i++) {
                WorkflowImageSettings.check(cancelled);
                var entry = entries.get(i);
                progress.accept((double)i / entries.size(), "Checking " + entry.getImageName());
                try (var server = entry.readImageData().getServer()) {
                    var findings = inspect(server, settings, cancelled);
                    var problems = findings.problems();
                    var decision = problems.isEmpty() ? "PASS" : settings.onFailure().name();
                    report.add(Map.of("imageId", entry.getID(), "image", entry.getImageName(),
                            "decision", decision, "issues", problems, "saturatedPercent", findings.saturation()));
                    if (!problems.isEmpty() && settings.onFailure() == Action.STOP)
                        throw new IllegalStateException(entry.getImageName() + " · " + String.join(" · ", problems));
                    if (problems.isEmpty() || settings.onFailure() == Action.CONTINUE) accepted.add(entry);
                    progress.accept((double)(i + 1) / entries.size(), entry.getImageName() + " · " + decision
                            + (problems.isEmpty() ? "" : " · " + String.join(" · ", problems)));
                }
            }
        } finally {
            Files.writeString(folder.resolve("image-check.json"), Workflow.JSON.toJson(report));
        }
        return accepted;
    }

    static List<String> preview(ImageServer<BufferedImage> server, JsonObject config, BooleanSupplier cancel) throws IOException {
        var settings=Workflow.JSON.fromJson(config,Settings.class);
        return inspect(server,settings,cancel).problems().stream().map(s->settings.onFailure().name()+" · "+s).toList();
    }

    private record Findings(List<String> problems, Map<String, Double> saturation) {}

    private static Findings inspect(ImageServer<BufferedImage> server, Settings settings,
                                    BooleanSupplier cancelled) throws IOException {
        var problems = new ArrayList<String>();
        var cal = server.getPixelCalibration();
        if (settings.calibration() && (!cal.hasPixelSizeMicrons() || !positive(cal.getPixelWidthMicrons())
                || !positive(cal.getPixelHeightMicrons())))
            problems.add("Missing or invalid XY pixel size in µm.");
        var names = server.getMetadata().getChannels().stream().map(channel -> channel.getName()).toList();
        var bands = new ArrayList<Integer>();
        for (var name : settings.channels()) {
            int band = names.indexOf(name);
            if (band < 0) problems.add("Missing channel: " + name);
            else if (band != names.lastIndexOf(name)) problems.add("Ambiguous channel: " + name);
            else bands.add(band);
        }
        var values = new LinkedHashMap<String, Double>();
        if (settings.saturation()) {
            var ceiling = settings.ceiling();
            if (ceiling == null && server.getPixelType().isFloatingPoint()) {
                problems.add("Floating-point pixels require an explicit saturation intensity.");
            } else {
                if (settings.channels().isEmpty())
                    for (int band = 0; band < names.size(); band++) bands.add(band);
                int[] checked = bands.stream().mapToInt(Integer::intValue).toArray();
                var counts = sample(server, checked, ceiling == null ? server.getPixelType().getUpperBound().doubleValue() : ceiling,
                        cancelled);
                for (int i = 0; i < checked.length; i++) {
                    var name = names.get(checked[i]);
                    if (names.indexOf(name) != names.lastIndexOf(name)) name += " (" + (checked[i] + 1) + ")";
                    if (counts[i][1] == 0) {
                        problems.add("No finite samples in " + name + ".");
                        continue;
                    }
                    double ratio = 100.0 * counts[i][0] / counts[i][1];
                    values.put(name, ratio);
                    if (ratio > settings.maxPercent())
                        problems.add(String.format(Locale.ROOT, "%s: %.2f%% saturated (maximum %.2f%%).",
                                name, ratio, settings.maxPercent()));
                }
            }
        }
        return new Findings(problems, values);
    }

    private static long[][] sample(ImageServer<BufferedImage> server, int[] bands, double ceiling,
                                   BooleanSupplier cancelled) throws IOException {
        var counts = new long[bands.length][2];
        if (bands.length == 0) return counts;
        int width = Math.min(32, server.getWidth());
        int height = Math.min(32, server.getHeight());
        int gridX = Math.clamp(server.getWidth() / width, 1, 4);
        int gridY = Math.clamp(server.getHeight() / height, 1, 4);
        int times = Math.min(3, server.nTimepoints());
        int planes = Math.min(4, server.nZSlices());
        for (int ti = 0; ti < times; ti++) {
            int t = spread(ti, times, server.nTimepoints() - 1);
            for (int zi = 0; zi < planes; zi++) {
                int z = spread(zi, planes, server.nZSlices() - 1);
                for (int gy = 0; gy < gridY; gy++) {
                    int y = spread(gy, gridY, server.getHeight() - height);
                    for (int gx = 0; gx < gridX; gx++) {
                        WorkflowImageSettings.check(cancelled);
                        int x = spread(gx, gridX, server.getWidth() - width);
                        var image = server.readRegion(RegionRequest.createInstance(server.getPath(), 1, x, y, width, height, z, t));
                        if (image == null) continue;
                        var raster = image.getRaster();
                        for (int i = 0; i < bands.length; i++) {
                            if (bands[i] >= raster.getNumBands()) throw new IOException("Image channel metadata differs from its raster.");
                            for (int row = 0; row < image.getHeight(); row++)
                                for (int col = 0; col < image.getWidth(); col++) {
                                    var value = raster.getSampleDouble(col, row, bands[i]);
                                    if (!Double.isFinite(value)) continue;
                                    counts[i][1]++;
                                    if (value >= ceiling) counts[i][0]++;
                                }
                        }
                    }
                }
            }
        }
        return counts;
    }

    private static int spread(int position, int count, int last) {
        return count == 1 ? last / 2 : (int)Math.round((double)position * last / (count - 1));
    }

    private static boolean positive(double value) { return Double.isFinite(value) && value > 0; }

    private WorkflowImageCheck() {}
}
