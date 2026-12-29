
package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.projects.Projects;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Runs an existing graph against local OME-Zarr inputs without creating a JavaFX window. */
public final class HeadlessWorkflow {
    static boolean bilayers() { return "1".equals(System.getenv("QUPATH_CI_BILAYERS")); }
    static boolean animate() { return !System.getenv().getOrDefault("QUPATH_CI_ANIMATION", "").isBlank(); }

    public static void main(String[] args) {
        int exitCode = 1;
        var status = new JsonObject();
        try {
            if (args.length < 2) {
                exitCode = 2;
                throw new IllegalArgumentException("Usage: HeadlessWorkflow <workflow.json> <new-project-directory> [image.ome.zarr ...]");
            }
            var inputs = new ArrayList<Path>();
            for (int i = 2; i < args.length; i++) inputs.add(Path.of(args[i]));
            status = run(Path.of(args[0]), Path.of(args[1]), inputs);
            if ("Finished".equals(status.get("state").getAsString())) exitCode = 0;
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            status.addProperty("state","Failed");
            status.addProperty("message", failure.getMessage() == null ? failure.toString() : failure.getMessage());
        }
        try {
            String json = Workflow.JSON.toJson(status);
            System.out.println(json);
            var file = System.getenv("QUPATH_CI_STATUS");
            if (file != null && !file.isBlank()) Files.writeString(Path.of(file),json);
        } catch (Exception failure) {
            failure.printStackTrace(System.err);
            exitCode = 1;
        }
        // Some QuPath adapters start non-daemon services. The CLI owns this JVM.
        System.exit(exitCode);
    }

    public static JsonObject run(Path definition, Path projectDirectory, List<Path> paths) throws Exception {
        var file = definition.toRealPath();
        var recipe = Workflow.read(file);
        if (bilayers()) recipe = WorkflowBundle.bind(recipe,file.getParent());
        var graph = prepare(recipe, file.getParent());
        graph.order();
        var inputPaths = new ArrayList<Path>();
        for (var input : paths) {
            var path = input.toRealPath();
            if (!Files.isDirectory(path) || !path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zarr")
                    || !(Files.isRegularFile(path.resolve(".zgroup")) || Files.isRegularFile(path.resolve("zarr.json"))))
                throw new IOException("Expected a local OME-Zarr image directory: " + input);
            inputPaths.add(path);
        }
        if (graph.has(Workflow.Kind.INPUT) && inputPaths.isEmpty())
            throw new IllegalArgumentException("Select at least one local OME-Zarr input for Project images.");
        if (!graph.has(Workflow.Kind.INPUT) && !inputPaths.isEmpty())
            throw new IllegalArgumentException("This workflow uses HCS Plate settings as its only image source.");
        var directory = Files.createDirectories(projectDirectory.toAbsolutePath().normalize());
        try (var contents = Files.list(directory)) {
            if (contents.findAny().isPresent()) throw new IOException("Choose a new or empty project directory: " + directory);
        }

        // Plate-only workflows can construct image servers directly. Initialize QuPath's
        // builder serialization before the first project save as the desktop launcher does.
        ImageServers.getServerBuilderFactory();
        var project = Projects.createProject(directory.toFile(), BufferedImage.class);
        stageClassifiers(file.getParent(), directory);
        var entries = new ArrayList<ProjectImageEntry<BufferedImage>>();
        for (var path : inputPaths) {
            try (var server = ImageServers.buildServer(path.toUri())) {
                var entry = project.addImage(server.getBuilder());
                entry.setImageName(path.getFileName().toString());
                var data = entry.readImageData();
                try (var imported = data.getServer()) {
                    if (NgffInput.restoreCalibration(path, data)) entry.saveImageData(data);
                }
                entries.add(entry);
            }
        }
        project.syncChanges();

        var runner = new WorkflowRun(null, project, graph, file.getFileName().toString(), entries, () -> {});
        JsonObject status;
        try {
            status = runner.executeHeadless();
        } finally {
            runner.series.close();
        }
        if (status.has("output")) {
            var folder = Path.of(status.get("output").getAsString());
            if (animate() && "Finished".equals(status.get("state").getAsString())) {
                var destination = Path.of(System.getenv("QUPATH_CI_ANIMATION"));
                var run = new AnimationRun(project,file.getFileName().toString(),folder);
                var options = new AnimationExport.Options("CI Workflow", "", 1440, 24, true, true,
                        AnimationExport.scripts(graph), true, Math.max(1,run.inputs.size()), 0, true);
                if (run.inputs.isEmpty()) throw new IOException("No recorded images for HTML replay.");
                var replay = new AnimationExport(run,run.inputs.getFirst(),options,()->false,System.out::println);
                status.add("animation",Workflow.JSON.toJsonTree(replay.write(destination)));
            }
            Files.writeString(folder.resolve("run-summary.json"), Workflow.JSON.toJson(status));
        }
        return status;
    }

    static void stageClassifiers(Path base, Path project) throws IOException, ClassNotFoundException {
        var relative = Path.of("classifiers");
        for (var kind : List.of("pixel_classifiers", "object_classifiers")) {
            var source = base.resolve(relative).resolve(kind);
            if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) continue;
            // QP registers QuPath's native OpenCV and classifier Gson adapters.
            Class.forName("qupath.lib.scripting.QP");
            var target = Files.createDirectories(project.resolve(relative).resolve(kind));
            try (var files = Files.newDirectoryStream(source, "*.json")) {
                for (var file : files) {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                        Files.copy(file, target.resolve(file.getFileName()));
                }
            }
        }
    }

    private static Workflow prepare(Workflow graph, Path base) {
        var python = System.getenv("QUPATH_FULL_PYTHON");
        var steps = graph.steps().stream().map(step -> {
            var settings = step.settings().deepCopy();
            if (settings.has("python") && python != null && !python.isBlank()) settings.addProperty("python", python);
            if (step.kind() == Workflow.Kind.HCS_PLATE) {
                resolveFile(settings, "platePath", base);
                if (settings.get("platePaths") instanceof com.google.gson.JsonArray plates) {
                    for (int i = 0; i < plates.size(); i++) {
                        if (plates.get(i) instanceof com.google.gson.JsonPrimitive plate && plate.isString())
                            plates.set(i, new com.google.gson.JsonPrimitive(resolvePath(plate.getAsString(), base)));
                    }
                }
            }
            if (step.kind() == Workflow.Kind.SEGMENTATION) resolveFile(settings, "model", base);
            if (step.kind() == Workflow.Kind.DENOISE) resolveFile(settings, "weights", base);
            if (step.kind() == Workflow.Kind.CONFLUENCE) resolveFile(settings, "classifierFile", base);
            return new Workflow.Step(step.id(), step.kind(), step.x(), step.y(), settings, step.bypass());
        }).toList();
        return new Workflow(graph.version(), steps, graph.links());
    }

    private static void resolveFile(JsonObject settings, String key, Path base) {
        if (!settings.has(key) || !settings.get(key).isJsonPrimitive()) return;
        settings.addProperty(key, resolvePath(settings.get(key).getAsString(), base));
    }

    private static String resolvePath(String value, Path base) {
        if (value.isBlank() || value.matches("(?is)^(https?|file):/.*")) return value;
        var path = Path.of(value);
        return !path.isAbsolute() && Files.exists(base.resolve(path)) ? base.resolve(path).normalize().toString() : value;
    }

    private HeadlessWorkflow() {}
}
