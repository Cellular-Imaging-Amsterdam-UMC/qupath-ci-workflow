package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.application.Platform;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.viewer.QuPathViewer;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObject;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class WorkflowImageObjects {
    record Options(boolean detections, boolean annotations) {
        static Options read(JsonObject settings) {
            return new Options(flag(settings, "deleteDetections"), flag(settings, "deleteAnnotations"));
        }

        private static boolean flag(JsonObject settings, String key) {
            var value = settings.get(key);
            if (value == null) return false;
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
                throw new IllegalArgumentException(key + " must be true or false.");
            return value.getAsBoolean();
        }

        boolean enabled() { return detections || annotations; }
    }

    record Removed(long detections, long annotations, int images) {
        String summary() {
            return "Deleted " + count(detections, "detection") + " and " + count(annotations, "annotation")
                    + " from " + count(images, "image") + ".";
        }

        private static String count(long count, String noun) {
            return count + " " + noun + (count == 1 ? "" : "s");
        }
    }

    private static List<ImageData<BufferedImage>> openInputs(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries) {
        if (gui.getProject() != project)
            throw new IllegalStateException("The active project changed.");
        var selected = new java.util.HashSet<>(entries);
        return gui.getViewerManager().getAllViewers().stream()
                .map(QuPathViewer::getImageData)
                .filter(data -> data != null && selected.contains(project.getEntry(data)))
                .distinct()
                .toList();
    }

    /** Save only the open project inputs, once before cleanup. Later edits still require review. */
    static int autosaveInputs(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, BooleanSupplier cancelled) throws Exception {
        if (gui == null || entries.isEmpty()) return 0;
        // Serialize the live hierarchy on the UI thread, as with a normal project save.
        return applyOnFx(() -> {
            var open = openInputs(gui, project, entries);
            var pending = new LinkedHashMap<ProjectImageEntry<BufferedImage>, ImageData<BufferedImage>>();
            for (var data : open) {
                if (!data.isChanged()) continue;
                var entry = project.getEntry(data);
                if (pending.putIfAbsent(entry, data) != null)
                    throw new IOException("Multiple edited copies of " + entry.getImageName()
                            + " are open. Resolve the conflicting edits before running.");
            }
            for (var edit : pending.entrySet()) {
                WorkflowImageSettings.check(cancelled);
                saveInput(edit.getKey(), edit.getValue());
            }
            return pending.size();
        });
    }

    static void saveInput(ProjectImageEntry<BufferedImage> entry, ImageData<BufferedImage> data) throws IOException {
        try {
            entry.saveImageData(data);
            data.setChanged(false);
        } catch (IOException | RuntimeException error) {
            // Some project implementations clear the changed flag before they finish writing.
            data.setChanged(true);
            throw new IOException("Could not save " + entry.getImageName() + " before processing. "
                    + java.util.Objects.toString(error.getMessage(), error.getClass().getSimpleName()), error);
        }
    }

    static List<ImageData<BufferedImage>> requireSaved(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, String operation) {
        var open = openInputs(gui, project, entries);
        if (open.stream().anyMatch(ImageData::isChanged))
            throw new IllegalStateException("Save the selected open images before " + operation + ".");
        return open;
    }

    static void refreshHierarchy(ImageData<BufferedImage> shown, ImageData<BufferedImage> saved) {
        shown.getHierarchy().getSelectionModel().clearSelection();
        shown.getHierarchy().setHierarchy(saved.getHierarchy());
        shown.setChanged(false);
    }

    record Processed(boolean changed, Map<String, ?> details) {}

    @FunctionalInterface
    interface Processor {
        Processed apply(ImageData<BufferedImage> data) throws Exception;
    }

    static List<ProjectImageEntry<BufferedImage>> process(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, Path report, String operation, BooleanSupplier cancelled,
            BiConsumer<Double, String> progress, Processor processor) throws Exception {
        if (gui != null)
            applyOnFx(() -> requireSaved(gui, project, entries, operation));
        var reportItems = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < entries.size(); i++) {
            WorkflowImageSettings.check(cancelled);
            var entry = entries.get(i);
            progress.accept((double) i / entries.size(), entry.getImageName() + " · " + operation);
            long begin=System.nanoTime();
            var data = entry.readImageData();
            try (var server = data.getServer()) {
                RunStats.elapsed("read",begin);
                long measured=System.nanoTime();
                var result = processor.apply(data);
                if(operation.contains("measur"))RunStats.elapsed("measure",measured);
                long saved=System.nanoTime();
                WorkflowImageSettings.check(cancelled);
                if (result.changed()) saveObjects(gui, project, entry, data, operation, cancelled);
                RunStats.elapsed("write",saved);
                var item = new LinkedHashMap<String, Object>();
                item.put("imageId", entry.getID());
                item.put("image", entry.getImageName());
                item.putAll(result.details());
                reportItems.add(item);
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException(entry.getImageName() + " · " + error.getMessage(), error);
            }
            progress.accept((i + 1.0) / entries.size(), entry.getImageName() + " · Done");
        }
        Files.writeString(report, Workflow.JSON.toJson(reportItems));
        return List.copyOf(entries);
    }

    static void saveObjects(QuPathGUI gui, Project<BufferedImage> project,
            ProjectImageEntry<BufferedImage> entry, ImageData<BufferedImage> data,
            String operation, BooleanSupplier cancelled) throws Exception {
        WorkflowImageSettings.check(cancelled);
        if (gui == null) {
            entry.saveImageData(data);
            return;
        }
        applyOnFx(() -> {
            WorkflowImageSettings.check(cancelled);
            var open = requireSaved(gui, project, List.of(entry), operation);
            entry.saveImageData(data);
            for (var shown : open) refreshHierarchy(shown, data);
            return null;
        });
    }

    static Removed remove(QuPathGUI gui, Project<BufferedImage> project, List<ProjectImageEntry<BufferedImage>> entries,
            Options options, BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (gui != null)
            applyOnFx(() -> requireSaved(gui, project, entries, "deleting objects"));
        long detections = 0;
        long annotations = 0;
        int changed = 0;
        for (int i = 0; i < entries.size(); i++) {
            WorkflowImageSettings.check(cancelled);
            var entry = entries.get(i);
            progress.accept((double) i / entries.size(), entry.getImageName() + " · Clearing workflow objects");
            try {
                if (!entry.hasImageData()) continue;
                var data = entry.readImageData();
                try (var server = data.getServer()) {
                    var hierarchy = data.getHierarchy();
                    var remove = new ArrayList<PathObject>();
                    if (options.detections())
                        remove.addAll(hierarchy.getDetectionObjects());
                    int detectionCount = remove.size();
                    if (options.annotations())
                        remove.addAll(hierarchy.getAnnotationObjects());
                    if (remove.isEmpty()) continue;

                    // Retain every unselected child object even if its parent is removed.
                    hierarchy.removeObjects(remove, true);
                    saveObjects(gui, project, entry, data, "deleting objects", cancelled);
                    detections += detectionCount;
                    annotations += remove.size() - detectionCount;
                    changed++;
                }
            } catch (CancellationException | InterruptedException error) {
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                throw error;
            } catch (Exception error) {
                throw new IOException(new Removed(detections, annotations, changed).summary()
                        + " Could not finish " + entry.getImageName() + ". "
                        + (error.getMessage() == null ? error.toString() : error.getMessage()), error);
            }
        }
        return new Removed(detections, annotations, changed);
    }

    static <T> T applyOnFx(java.util.concurrent.Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        Platform.runLater(task);
        try {
            return task.get();
        } catch (InterruptedException error) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw error;
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception failure) throw failure;
            if (error.getCause() instanceof Error failure) throw failure;
            throw error;
        }
    }

    private WorkflowImageObjects() {}
}
