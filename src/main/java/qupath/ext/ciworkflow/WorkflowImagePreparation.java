
package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.application.Platform;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerBuilder.ServerBuilder;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.images.servers.TransformedServerBuilder;
import qupath.lib.images.servers.ZProjectedImageServer.Projection;
import qupath.lib.images.writers.ome.zarr.PyramidalOMEZarrWriter;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImageRegion;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowImagePreparation {
    private enum ProjectionOption { NONE, MAX, MEAN, MIN, SUM, MEDIAN, STANDARD_DEVIATION }
    private enum Crop { NONE, ANNOTATIONS }

    private record Settings(List<String> channels, ProjectionOption projection, Crop crop, String annotationClass) {
        Settings {
            channels = channels == null ? List.of() : List.copyOf(channels);
            Objects.requireNonNull(projection, "Select a Z projection.");
            Objects.requireNonNull(crop, "Select the crop mode.");
            annotationClass = Objects.toString(annotationClass, "").strip();
            if (channels.isEmpty() && projection == ProjectionOption.NONE && crop == Crop.NONE)
                throw new IllegalArgumentException("Select channels, a Z projection or a crop.");
        }
    }

    private record CropRegion(ImageRegion region, String label) {}
    private record Prepared(String title, ServerBuilder<BufferedImage> server, ImageData.ImageType type,
                            qupath.lib.color.ColorDeconvolutionStains stains, Path path, Map<String, String> metadata) {}

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> image, JsonObject config) {
        var settings = config.isEmpty() ? null : Workflow.JSON.fromJson(config, Settings.class);
        var channels = WorkflowImageSettings.channels(settings == null ? List.of() : settings.channels(), image.getServer());
        var projection = new ComboBox<ProjectionOption>();
        projection.getItems().setAll(ProjectionOption.values());
        projection.setValue(settings == null ? ProjectionOption.NONE : settings.projection());
        var crop = new ComboBox<String>();
        crop.getItems().setAll("No crop", "One image per annotation");
        crop.getSelectionModel().select(settings == null ? 0 : settings.crop().ordinal());
        var annotation = new TextField(settings == null ? "" : settings.annotationClass());
        annotation.setPromptText("All area annotations");
        annotation.disableProperty().bind(crop.getSelectionModel().selectedIndexProperty().isEqualTo(0));
        var details = new Label("Crops cover the annotation bounds across all Z slices and time points. Output is saved as new OME-Zarr project images.");
        details.setWrapText(true);
        details.setMinHeight(javafx.scene.layout.Region.USE_PREF_SIZE);
        return WorkflowImageSettings.show(owner, "Image Preparation", new VBox(9,
                new Label("Channels in output order (leave empty to keep all)"), channels,
                new Label("Z projection per time point"), projection, new Label("Crop"), crop,
                new Label("Annotation class (optional, exact name)"), annotation, details), () ->
                Workflow.JSON.toJsonTree(new Settings(WorkflowImageSettings.names(channels), projection.getValue(),
                        Crop.values()[crop.getSelectionModel().getSelectedIndex()], annotation.getText())).getAsJsonObject());
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        var settings = Workflow.JSON.fromJson(config, Settings.class);
        var generated = new ArrayList<Prepared>();
        for (int i = 0; i < entries.size(); i++) {
            WorkflowImageSettings.check(cancelled);
            var entry = entries.get(i);
            long beforeRead=System.nanoTime();
            var data = entry.readImageData();
            try (var source = data.getServer()) {
                RunStats.elapsed("read",beforeRead);
                var channelNames = source.getMetadata().getChannels().stream().map(channel -> channel.getName()).toList();
                var indices = new int[settings.channels().size()];
                for (int c = 0; c < indices.length; c++) {
                    var name = settings.channels().get(c);
                    indices[c] = channelNames.indexOf(name);
                    if (indices[c] < 0 || indices[c] != channelNames.lastIndexOf(name))
                        throw new IllegalArgumentException(entry.getImageName() + " · Missing or ambiguous channel: " + name);
                }
                var regions = settings.crop() == Crop.NONE ? List.of(new CropRegion(null, "")) : crops(data, settings.annotationClass());
                if (regions.isEmpty()) throw new IllegalArgumentException(entry.getImageName() + " · No matching area annotations.");
                for (int n = 0; n < regions.size(); n++) {
                    WorkflowImageSettings.check(cancelled);
                    var region = regions.get(n);
                    progress.accept((i + (double)n / regions.size()) / entries.size(), entry.getImageName() + " · Preparing"
                            + (regions.size() == 1 ? "" : " crop " + (n + 1) + " / " + regions.size()));
                    var builder = new TransformedServerBuilder(source);
                    if (region.region() != null) builder.crop(region.region());
                    if (indices.length > 0) builder.extractChannels(indices);
                    if (settings.projection() != ProjectionOption.NONE && source.nZSlices() > 1)
                        builder.zProject(Projection.valueOf(settings.projection().name()));
                    var transformed = builder.build();
                    var path = folder.resolve(String.format(Locale.ROOT, "%04d-%04d-prepared.ome.zarr", i + 1, n + 1));
                    try {
                        int longest = Math.max(transformed.getWidth(), transformed.getHeight());
                        int shortest = Math.min(transformed.getWidth(), transformed.getHeight());
                        var scales = java.util.stream.IntStream.range(0, 24).mapToDouble(level -> Math.scalb(1.0, level))
                                .takeWhile(scale -> scale == 1 || longest > 2048 && longest / (scale / 2) > 1024 && shortest >= scale)
                                .toArray();
                        long writing=System.nanoTime();
                        new PyramidalOMEZarrWriter.Builder(transformed).tileSize(longest <= 2048 ? longest : 1024)
                                .downsamples(scales)
                                .onProgress(fraction -> {
                                    if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException("Workflow stopped.");
                                })
                                .build(path.toString()).writeImage();
                        WorkflowImageSettings.check(cancelled);
                        WorkflowAcquisition.copy(source, path, indices);
                        WorkflowTiming.write(path, source.getPixelCalibration(), transformed.nTimepoints());
                        RunStats.elapsed("write",writing);
                    } finally {
                        if (transformed != source) transformed.close();
                    }
                    try (var exported = ImageServers.buildServer(path.toUri())) {
                        // A nested .zarr token in the derived name makes downstream writers split the path too early.
                        var stem = entry.getImageName().replaceAll("(?i)(?:\\.ome)?\\.zarr\\b", "");
                        generated.add(new Prepared(stem + " · " + region.label() + "Prepared", exported.getBuilder(),
                                exported.isRGB() ? data.getImageType()
                                        : data.isFluorescence() ? ImageData.ImageType.FLUORESCENCE : ImageData.ImageType.OTHER,
                                exported.isRGB() ? data.getColorDeconvolutionStains() : null, path,
                                entry.getMetadata().entrySet().stream().filter(item -> WorkflowTiming.isInheritedMetadata(item.getKey()))
                                        .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue))));
                    }
                }
            }
            progress.accept((i + 1.0) / entries.size(), entry.getImageName() + " · Prepared");
        }

        var add = new FutureTask<>(() -> {
            WorkflowImageSettings.check(cancelled);
            if (gui != null && gui.getProject() != project) throw new IllegalStateException("The active project changed.");
            var output = new ArrayList<ProjectImageEntry<BufferedImage>>();
            try {
                for (var item : generated) {
                    var entry = project.addImage(item.server());
                    output.add(entry);
                    entry.setImageName(item.title());
                    entry.getMetadata().putAll(item.metadata());
                    var data = entry.readImageData();
                    try (var server = data.getServer()) {
                        data.setImageType(item.type());
                        if (item.stains() != null) data.setColorDeconvolutionStains(item.stains());
                        WorkflowTiming.restore(item.path(), data);
                        entry.saveImageData(data);
                    }
                }
                project.syncChanges();
                if (gui != null) gui.refreshProject();
                return List.copyOf(output);
            } catch (Exception e) {
                project.removeAllImages(output, false);
                try { project.syncChanges(); }
                catch (Exception rollback) { e.addSuppressed(rollback); }
                throw e;
            }
        });
        if (gui == null) add.run(); else Platform.runLater(add);
        return add.get();
    }

    private static List<CropRegion> crops(ImageData<BufferedImage> data, String annotationClass) {
        var server = data.getServer();
        var regions = new ArrayList<CropRegion>();
        for (var object : data.getHierarchy().getAnnotationObjects()) {
            var roi = object.getROI();
            if (roi == null || !roi.isArea() || !annotationClass.isEmpty()
                    && (object.getPathClass() == null || !annotationClass.equals(object.getPathClass().toString()))) continue;
            int x = Math.clamp((int)Math.floor(roi.getBoundsX()), 0, server.getWidth());
            int y = Math.clamp((int)Math.floor(roi.getBoundsY()), 0, server.getHeight());
            int right = Math.clamp((int)Math.ceil(roi.getBoundsX() + roi.getBoundsWidth()), 0, server.getWidth());
            int bottom = Math.clamp((int)Math.ceil(roi.getBoundsY() + roi.getBoundsHeight()), 0, server.getHeight());
            if (right > x && bottom > y) {
                var name = object.getName();
                var label = (name == null || name.isBlank() ? "Crop " + (regions.size() + 1) : name);
                regions.add(new CropRegion(ImageRegion.createInstance(x, y, right - x, bottom - y, -1, -1), label + " · "));
            }
        }
        return regions;
    }

    private WorkflowImagePreparation() {}
}
