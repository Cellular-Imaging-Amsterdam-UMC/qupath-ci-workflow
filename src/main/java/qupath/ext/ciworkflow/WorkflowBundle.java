package qupath.ext.ciworkflow;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static qupath.ext.ciworkflow.Workflow.*;

/** Create a portable copy of a trusted desktop recipe. Never extracts or executes a bundle. */
public final class WorkflowBundle {
    private static final String DEFINITION = "workflow.json";
    private static final String SUFFIX = ".ciworkflow.zip";
    private static final Pattern FILE = Pattern.compile("[^/\\\\:\\p{Cntrl}*?\"<>|]+");
    private static final Pattern PATH = Pattern.compile("(?i)^(?:[a-z]:[\\\\/]|[\\\\/]|~[/\\\\]|[.]{2}[/\\\\]|(?:file|s3|https?):/+)");
    private static final Pattern PRIVATE = Pattern.compile("(?i).*(password|passwd|secret|credential|api[_-]?key|token|private[_-]?key).*");
    private static final Pattern INLINE = Pattern.compile("(?i)(?:[a-z]:\\\\\\\\?[^\\s]+\\\\|/Users/|/home/|(?:password|token|api[_-]?key)\\s*[:=]\\s*['\"][^'\"]+)");
    private static final Set<String> PERSONAL = Set.of("projectimages", "platepath", "platepaths", "outputdir",
            "outputdirectory", "outputpath", "outputfolder", "destination", "scriptpath", "scriptfile",
            "rscript", "rexecutable", "pythonexecutable", "pythonpath", "username", "connection", "serverurl");
    private static final Pattern MODEL_FILE = Pattern.compile("(?i).+\\.(pt|pth|ckpt|h5|hdf5|onnx|safetensors|pb|zip|bin)");
    private static final Set<String> CONFIG = Set.of("config.json","config.yaml","thresholds.json","thresholds.yaml",
            "train_config.yaml","rdf.yaml","model.json","model.yaml","weights.json");

    private record Asset(String path, long size, String sha256) {}
    private record Manifest(String format, int version, String workflow, String input, boolean scripts, List<Asset> assets) {}
    private final Path project;
    private final boolean workerModels;
    private final Path base;
    private final Map<String,Path> files = new LinkedHashMap<>();

    private WorkflowBundle(Path project, Path base, boolean workerModels) {
        this.workerModels = workerModels;
        this.project = project;
        this.base = base;
    }

    /** Source files are read only at bundle creation. The editor graph and project stay unchanged. */
    static void export(Workflow source, Path project, Path base, Path target, boolean allWells, boolean workerModels) throws IOException {
        var bundle = new WorkflowBundle(project, base, workerModels);
        var graph = bundle.portable(source, allWells);
        bundle.write(graph, target.toAbsolutePath().normalize());
    }

    static boolean scripts(Workflow graph) {
        return graph.steps().stream().anyMatch(s -> !s.bypass() && (s.kind() == Kind.ANALYSIS || s.kind() == Kind.GROOVY));
    }

    static void validateSource(Workflow source) {
        if (source.steps().stream().filter(s -> s.kind().isSource()).count() != 1)
            throw new IllegalArgumentException("Use one Project images or one HCS Plate source.");
        for (var s : source.steps()) {
            if (s.kind() == Kind.OMERO_RESULTS && !s.bypass())
                throw new IllegalArgumentException("Remove or bypass Send to OMERO. BIOMERO returns the results.");
            if (s.kind() == Kind.HCS_PLATE && s.settings().has("platePaths")
                    && s.settings().getAsJsonArray("platePaths").size() > 1)
                throw new IllegalArgumentException("Select only one plate for Bilayers.");
        }
    }

    private Workflow portable(Workflow source, boolean allWells) throws IOException {
        validateSource(source);
        var steps = new ArrayList<Step>();
        var ids = new HashSet<String>();
        for (var s : source.steps()) {
            if (s.kind() == Kind.OMERO_RESULTS) continue;
            var settings = s.bypass() ? new JsonObject() : s.settings().deepCopy();
            clean(settings);
            if (s.kind().offersRetention()) settings.addProperty(KEEP_OUTPUT, false);
            if (!s.bypass()) switch (s.kind()) {
                case INPUT -> settings.keySet().retainAll(Set.of("deleteAnnotations","deleteDetections"));
                case HCS_PLATE -> {
                    settings.keySet().retainAll(Set.of("plateRows","plateColumns","wells","imageType","importCells",KEEP_OUTPUT));
                    if (allWells) for (String key : List.of("wells","plateRows","plateColumns")) settings.remove(key);
                    if (!settings.has("importCells")) settings.addProperty("importCells", false);
                }
                case SEGMENTATION -> model(s, settings, "model");
                case DENOISE -> model(s, settings, "weights");
                case PIXELS, OBJECT_CLASSIFIER -> classifier(s, settings);
                case CONFLUENCE -> {
                    if ("PIXEL_CLASSIFIER".equals(value(settings,"method"))) {
                        if (value(settings,"classifierFile").isBlank()) classifier(s, settings);
                        else model(s, settings, "classifierFile");
                    } else {
                        settings.remove("classifierFile");
                        settings.remove("classifier");
                    }
                }
                case GROOVY, ANALYSIS -> {
                    var script = value(settings,"script");
                    if (script.isBlank()) throw new IOException("Please embed the script for " + s.id() + ".");
                    if (INLINE.matcher(script).find()) throw new IOException("Review local paths or credentials in " + s.id() + ".");
                    if (settings.has("scriptName")) settings.addProperty("scriptName", leaf(value(settings,"scriptName")));
                }
                default -> {}
            }
            checkPortable(settings, s.id());
            steps.add(new Step(s.id(),s.kind(),s.x(),s.y(),settings,s.bypass()));
            ids.add(s.id());
        }
        var links = source.links().stream().filter(l -> ids.contains(l.source()) && ids.contains(l.target())).toList();
        var copy = new Workflow(source.version(),steps,links);
        copy.order();
        return copy;
    }

    private static String value(JsonObject settings, String key) {
        return settings.has(key) && settings.get(key).isJsonPrimitive() ? settings.get(key).getAsString() : "";
    }

    private static void clean(JsonElement node) {
        if (node instanceof JsonObject settings) {
            settings.keySet().removeIf(k -> PERSONAL.contains(k.toLowerCase(Locale.ROOT)) || PRIVATE.matcher(k).matches());
            if (settings.has("python")) settings.addProperty("python", "");
            // SuperPlot manual rows carry project-specific image IDs and names. Retain metadata keys.
            if (settings.get("design") instanceof JsonObject design) design.remove("rows");
            if (settings.has("keepTemporaryInputs")) settings.addProperty("keepTemporaryInputs", false);
            settings.entrySet().forEach(e -> clean(e.getValue()));
        } else if (node.isJsonArray()) node.getAsJsonArray().forEach(WorkflowBundle::clean);
    }

    private static void checkPortable(JsonElement data, String step) throws IOException {
        if (data.isJsonObject()) {
            for (var field : data.getAsJsonObject().entrySet()) {
                if (!field.getKey().equals("script")) checkPortable(field.getValue(), step + "." + field.getKey());
            }
        } else if (data.isJsonArray()) {
            for (var item : data.getAsJsonArray()) checkPortable(item, step);
        } else if (data.isJsonPrimitive() && data.getAsJsonPrimitive().isString()) {
            var value = data.getAsString();
            if (PATH.matcher(value).find() || Arrays.asList(value.split("/")).contains("..") || value.contains("\\"))
                throw new IOException("Remove local paths or URLs from " + step + ".");
        }
    }

    private static String safe(String name) throws IOException {
        if (!FILE.matcher(name).matches() || name.equals(".") || name.equals("..") || name.endsWith(".") || name.endsWith(" "))
            throw new IOException("Invalid asset name. Choose a simple filename without separators.");
        return name;
    }

    private static String leaf(String name) throws IOException {
        return safe(name.substring(1 + Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'))));
    }

    private void classifier(Step step, JsonObject settings) throws IOException {
        var name = safe(value(settings,"classifier"));
        var kind = step.kind() == Kind.OBJECT_CLASSIFIER ? "object_classifiers" : "pixel_classifiers";
        var entry = "classifiers/" + kind + "/" + name + ".json";
        var path = project.resolve(entry);
        if (!path.toRealPath().startsWith(project.toRealPath())) throw new IOException("Classifier must be in the project.");
        add(entry, path);
    }

    private void add(String entry, Path file) throws IOException {
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or linked model file: " + file);
        var existing = files.putIfAbsent(entry, file);
        if (existing != null && !existing.equals(file)) throw new IOException("Conflicting assets: " + entry);
    }

    private static Path models() {
        String root = System.getenv("QUPATH_BASE");
        return root == null || root.isBlank() ? null : Path.of(root).toAbsolutePath().normalize().resolve("models");
    }

    static boolean hasInstalledModels(Workflow graph) {
        var root = models();
        if (root == null) return false;
        for (var s : graph.steps()) {
            if (s.bypass() || s.kind() != Kind.SEGMENTATION && s.kind() != Kind.DENOISE) continue;
            var name = value(s.settings(),s.kind() == Kind.SEGMENTATION ? "model" : "weights");
            if (!name.isBlank() && Path.of(name).normalize().startsWith(root)) return true;
        }
        return false;
    }

    private void model(Step step, JsonObject settings, String key) throws IOException {
        String name = value(settings,key);
        if (name.isBlank()) return;
        // A bare preset identifier (e.g. cyto3) is resolved by the installed extension.
        if (key.equals("model") && name.matches("[a-zA-Z0-9_-]+") && !Files.exists(base.resolve(name))) return;
        var path = base.resolve(name).normalize();
        var root = models();
        if (workerModels && !key.equals("classifierFile") && root != null && path.startsWith(root)
                && path.toRealPath().startsWith(root.toRealPath())) {
            settings.addProperty(key,"models/" + root.relativize(path).toString().replace('\\','/'));
            return;
        }
        var filename = safe(path.getFileName().toString());
        String prefix = "assets/" + step.id() + "/" + filename;
        if (Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) && !key.equals("classifierFile")) {
            int weights = 0;
            try (var dir = Files.newDirectoryStream(path)) {
                for (var file : dir) {
                    var member = file.getFileName().toString();
                    if (MODEL_FILE.matcher(member).matches()) weights++;
                    else if (!CONFIG.contains(member)) continue;
                    add(prefix + "/" + safe(member), file);
                }
            }
            if (weights == 0) throw new IOException("Choose a supported local model folder for " + step.id() + ".");
        } else {
            if (key.equals("classifierFile") ? !filename.endsWith(".json") :
                    !MODEL_FILE.matcher(filename).matches() && !filename.matches("[a-zA-Z0-9_-]+"))
                throw new IOException("Unsupported model file for " + step.id() + ".");
            add(prefix, path);
            if (key.equals("model")) {
                var size = path.resolveSibling("size_" + filename + ".npy");
                if (Files.isRegularFile(size)) add("assets/" + step.id() + "/" + size.getFileName(),size);
            }
        }
        settings.addProperty(key, prefix);
    }

    /** Re-check the actual graph at the Java boundary. The launcher supplies the plate location after extraction. */
    static Workflow bind(Workflow graph, Path base) throws IOException {
        validateSource(graph);
        if (scripts(graph) && !"1".equals(System.getenv("QUPATH_CI_ALLOW_SCRIPTS")))
            throw new IOException("Executing scripts requires a trusted bundle and QUPATH_CI_ALLOW_SCRIPTS=1.");
        var copy = new ArrayList<Step>();
        for (var s : graph.steps()) {
            if (s.kind() == Kind.OMERO_RESULTS) throw new IOException("Send to OMERO is unavailable in Bilayers.");
            var settings = s.settings().deepCopy();
            String plate = value(settings,"platePath");
            clean(settings);
            if (s.kind().offersRetention()) settings.addProperty(KEEP_OUTPUT, false);
            checkPortable(settings,s.id());
            if (s.kind() == Kind.HCS_PLATE) {
                if (plate.isBlank() || !Path.of(plate).isAbsolute() || !Files.isDirectory(Path.of(plate))
                        || !plate.toLowerCase(Locale.ROOT).endsWith(".zarr"))
                    throw new IOException("Supply one local OME-Zarr plate.");
                settings.addProperty("platePath",plate);
            }
            if (!s.bypass()) {
                if (s.kind() == Kind.PIXELS || s.kind() == Kind.OBJECT_CLASSIFIER ||
                        s.kind() == Kind.CONFLUENCE && !value(settings,"classifier").isBlank()) safe(value(settings,"classifier"));
                String key = switch(s.kind()) {
                    case SEGMENTATION -> "model";
                    case DENOISE -> "weights";
                    case CONFLUENCE -> "classifierFile";
                    default -> null;
                };
                if (key != null && !value(settings,key).isBlank()) {
                    var path = value(settings,key);
                    if (path.startsWith("models/") && !key.equals("classifierFile")) {
                        var root = models();
                        if (root == null || !Files.isDirectory(root))
                            throw new IOException("Set QUPATH_BASE to the worker installation containing models.");
                        var model = root.resolve(path.substring("models/".length())).toRealPath();
                        if (model.equals(root.toRealPath()) || !model.startsWith(root.toRealPath()))
                            throw new IOException("Invalid worker model path for " + s.id() + ".");
                        settings.addProperty(key, model.toString());
                    } else if (!(key.equals("model") && path.matches("[a-zA-Z0-9_-]+"))) {
                        if (!path.startsWith("assets/" + s.id() + "/") || !base.resolve(path).toRealPath().startsWith(base.resolve("assets")))
                            throw new IOException("Missing or invalid asset for " + s.id() + ".");
                    }
                }
            }
            copy.add(new Step(s.id(),s.kind(),s.x(),s.y(),settings,s.bypass()));
        }
        return new Workflow(graph.version(),copy,graph.links());
    }

    private void write(Workflow graph, Path target) throws IOException {
        if (!target.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(SUFFIX))
            throw new IOException("Use a " + SUFFIX + " filename.");
        var temporary = Files.createTempFile(target.getParent(),".ci-bundle-",".part");
        try {
            var assets = new ArrayList<Asset>();
            try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                zip.setLevel(1);
                var json = JSON.toJson(graph).getBytes(StandardCharsets.UTF_8);
                if (json.length > 1024*1024) throw new IOException("Workflow definition exceeds 1 MiB.");
                assets.add(put(zip, DEFINITION, new ByteArrayInputStream(json)));
                for (String name : new TreeSet<>(files.keySet())) {
                    try (var input = Files.newInputStream(files.get(name),LinkOption.NOFOLLOW_LINKS)) {
                        assets.add(put(zip,name,input));
                    }
                }
                var manifest = new Manifest("qupath-ci-workflow",1,DEFINITION,graph.has(Kind.INPUT) ? "images" : "plate",scripts(graph),assets);
                put(zip,"manifest.json",new ByteArrayInputStream(JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8)));
            }
            Files.move(temporary,target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Asset put(ZipOutputStream zip, String path, InputStream input) throws IOException {
        MessageDigest sha;
        try {sha = MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
        var entry = new ZipEntry(path);
        entry.setTimeLocal(java.time.LocalDateTime.of(2000,1,1,0,0));
        zip.putNextEntry(entry);
        long size = new DigestInputStream(input,sha).transferTo(zip);
        zip.closeEntry();
        return new Asset(path,size,HexFormat.of().formatHex(sha.digest()));
    }

    public static void main(String[] args) throws IOException {
        var paths = new ArrayList<>(List.of(args));
        boolean all = paths.remove("--all-wells");
        boolean worker = paths.remove("--worker-models");
        if (paths.size() < 2 || paths.size() > 3) {
            System.err.println("Usage: WorkflowBundle <workflow.json> <new.ciworkflow.zip> [project-directory] [--all-wells] [--worker-models]");
            System.exit(2);
        }
        var file = Path.of(paths.getFirst()).toRealPath();
        var base = file.getParent();
        Path project = paths.size() == 3 ? Path.of(paths.get(2)).toRealPath()
                : base.getFileName().toString().equals("ci-workflows") ? base.getParent() : base;
        var graph = Workflow.read(file);
        if (scripts(graph)) System.err.println("Contains executable scripts. Review source and credentials before sharing.");
        export(graph,project,base,Path.of(paths.get(1)),all,worker);
        System.out.println("Created " + paths.get(1));
    }
}
