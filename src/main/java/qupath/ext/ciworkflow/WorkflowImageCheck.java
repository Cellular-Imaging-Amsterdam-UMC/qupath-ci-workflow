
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
                            double maxPercent, Double ceiling, Action onFailure, boolean quickSample) {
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

    private static final Settings DEFAULT = new Settings(true, List.of(), true, 1, null, Action.STOP, false);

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
        var quick=new CheckBox("Quick sample only (may miss local saturation)");
        quick.setSelected(settings.quickSample());
        quick.disableProperty().bind(saturation.selectedProperty().not());
        var details = new Label("Full scan checks every tile, Z plane and frame. Quick sampling uses up to 16 patches per plane, 4 planes and 3 frames. Specify a ceiling for float or lower bit-depth data.");
        details.setWrapText(true);
        details.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        return WorkflowImageSettings.show(owner, "Image Quality Check", new VBox(9, calibration,
                new Label("Required channels (one name per line)"), channels, saturation, quick,
                new Label("Maximum saturated pixels per checked channel (%)"), max,
                new Label("Saturation intensity"), ceiling, details, new Label("When a check fails"), action), () ->
                Workflow.JSON.toJsonTree(new Settings(calibration.isSelected(), WorkflowImageSettings.names(channels),
                        saturation.isSelected(), saturation.isSelected() ? Double.parseDouble(max.getText().strip()) : 0,
                        ceiling.getText().isBlank() || !saturation.isSelected() ? null : Double.parseDouble(ceiling.getText().strip()),
                        Action.values()[action.getSelectionModel().getSelectedIndex()],quick.isSelected())).getAsJsonObject());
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
                            "decision", decision, "issues", problems, "saturatedPercent", findings.saturation(),
                            "saturationMode",!settings.saturation()?"Off":settings.quickSample()?"Sample":"Full",
                            "coverage",findings.coverage()));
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

    private record Findings(List<String> problems, Map<String, Double> saturation, Map<String,Object> coverage) {}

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
        var coverage=new LinkedHashMap<String,Object>();
        if (settings.saturation()) {
            var ceiling = settings.ceiling();
            if (ceiling == null && server.getPixelType().isFloatingPoint()) {
                problems.add("Floating-point pixels require an explicit saturation intensity.");
            } else {
                if (settings.channels().isEmpty())
                    for (int band = 0; band < names.size(); band++) bands.add(band);
                int[] checked = bands.stream().mapToInt(Integer::intValue).toArray();
                var counts = sample(server, checked, ceiling == null ? server.getPixelType().getUpperBound().doubleValue() : ceiling,
                        settings.quickSample(),cancelled);
                for (int i = 0; i < checked.length; i++) {
                    var name = names.get(checked[i]);
                    if (names.indexOf(name) != names.lastIndexOf(name)) name += " (" + (checked[i] + 1) + ")";
                    if (counts[i][1] == 0) {
                        problems.add("No finite samples in " + name + ".");
                        continue;
                    }
                    double ratio = 100.0 * counts[i][0] / counts[i][1];
                    values.put(name, ratio);
                    coverage.put(name,Map.of("finitePixels",counts[i][1],"saturatedPixels",counts[i][0],
                            "worstFrame",counts[i][2]+1,"worstFramePercent",100.0*counts[i][3]/counts[i][4]));
                    if (ratio > settings.maxPercent())
                        problems.add(String.format(Locale.ROOT, "%s: %.2f%% saturated (maximum %.2f%%).",
                                name, ratio, settings.maxPercent()));
                }
            }
        }
        return new Findings(problems, values, coverage);
    }

    private static long[][] sample(ImageServer<BufferedImage> server, int[] bands, double ceiling,
                                   boolean quick,BooleanSupplier cancelled) throws IOException {
        var counts = new long[bands.length][5];
        if (bands.length == 0) return counts;
        int width = Math.min(quick?32:512, server.getWidth());
        int height = Math.min(quick?32:512, server.getHeight());
        int gridX = quick?Math.clamp(server.getWidth()/width,1,4):Math.ceilDiv(server.getWidth(),width);
        int gridY = quick?Math.clamp(server.getHeight()/height,1,4):Math.ceilDiv(server.getHeight(),height);
        int times = quick?Math.min(3,server.nTimepoints()):server.nTimepoints();
        int planes = quick?Math.min(4,server.nZSlices()):server.nZSlices();
        for (int ti = 0; ti < times; ti++) {
            int t = quick?spread(ti,times,server.nTimepoints()-1):ti;
            var frame=new long[bands.length][2];
            for (int zi = 0; zi < planes; zi++) {
                int z = spread(zi, planes, server.nZSlices() - 1);
                for (int gy = 0; gy < gridY; gy++) {
                    int y = quick?spread(gy,gridY,server.getHeight()-height):gy*height;
                    for (int gx = 0; gx < gridX; gx++) {
                        WorkflowImageSettings.check(cancelled);
                        int x = quick?spread(gx,gridX,server.getWidth()-width):gx*width;
                        int w=Math.min(width,server.getWidth()-x),h=Math.min(height,server.getHeight()-y);
                        long reading=System.nanoTime();
                        var image = server.readRegion(RegionRequest.createInstance(server.getPath(), 1, x, y, w, h, z, t));
                        RunStats.elapsed("read",reading);
                        if (image == null || image.getWidth()!=w || image.getHeight()!=h)
                            throw new IOException("Incomplete quality check at x="+x+", y="+y+", Z="+(z+1)+", T="+(t+1));
                        var raster = image.getRaster();
                        for (int i = 0; i < bands.length; i++) {
                            if (bands[i] >= raster.getNumBands()) throw new IOException("Image channel metadata differs from its raster.");
                            for (int row = 0; row < image.getHeight(); row++)
                                for (int col = 0; col < image.getWidth(); col++) {
                                    var value = raster.getSampleDouble(col, row, bands[i]);
                                    if (!Double.isFinite(value)) continue;
                                    frame[i][1]++;
                                    if (value >= ceiling) frame[i][0]++;
                                }
                        }
                    }
                }
            }
            for(int i=0;i<bands.length;i++){
                var a=counts[i];var b=frame[i];
                a[0]+=b[0];a[1]+=b[1];
                if(b[1]>0 && (a[4]==0 || b[0]/(double)b[1]>a[3]/(double)a[4])){
                    a[2]=t;a[3]=b[0];a[4]=b[1];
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
