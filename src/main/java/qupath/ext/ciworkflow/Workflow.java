package qupath.ext.ciworkflow;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;

record Workflow(int version, List<Step> steps, List<Link> links, CanvasLayout editor) {
    Workflow(int version,List<Step> steps,List<Link> links) { this(version,steps,links,new CanvasLayout()); }

    Workflow through(String id) {
        if(step(id).kind().isSource()) throw new IllegalArgumentException("Select a processing step.");
        var ids=upstreamIds(id);
        if(steps.stream().noneMatch(s -> ids.contains(s.id()) && s.kind().isSource()))
            throw new IllegalArgumentException("Connect this step to a source before running it.");
        return new Workflow(version,steps.stream().filter(s->ids.contains(s.id())).toList(),
                links.stream().filter(e->ids.contains(e.target())).toList(),editor);
    }

    // A disconnected card can be configured before it has a runnable subgraph.
    Set<String> upstreamIds(String id) {
        var ids=new HashSet<String>();
        ids.add(id);
        for (var node:sort(steps,links).reversed()) {
            if(ids.contains(node.id()))
                for(var edge:links) if(edge.target().equals(node.id())) ids.add(edge.source());
        }
        return ids;
    }

    boolean separateFields(){
        return steps.stream().anyMatch(s->s.kind()==Kind.HCS_PLATE && !s.keepOutputInProject());
    }

    Workflow view(CanvasLayout layout) {return new Workflow(version,steps,links,layout);}

    static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    static final String KEEP_OUTPUT = "keepOutputInProject";

    enum Port { IMAGES, OBJECTS, MEASUREMENTS, RESULTS }
    record Issue(String level, String message) {}

    enum Kind {
        INPUT("Project images", null),
        HCS_PLATE("HCS Plate", "qupath.ext.cihcs.WorkflowHcsPlate"),
        HCS_PLATE_QUALITY("HCS Plate Quality", "qupath.ext.cihcs.WorkflowHcsPlateQuality"),
        CONFLUENCE("CI Confluence", "qupath.ext.ciconfluence.WorkflowConfluence"),
        IMAGE_CHECK("Image Quality Check", "qupath.ext.ciworkflow.WorkflowImageCheck"),
        IMAGE_PREPARATION("Image Preparation", "qupath.ext.ciworkflow.WorkflowImagePreparation"),
        DRIFT_CORRECTION("CI Drift Correction", "qupath.ext.cidrift.WorkflowDriftCorrection"),
        DENOISE("CI Denoise", "qupath.ext.cidenoise.WorkflowDenoise"),
        WATERSHED("Watershed Cell Detection", "qupath.ext.ciworkflow.WorkflowWatershed"),
        SEGMENTATION("CI DL Segmentation", "qupath.ext.cidl.WorkflowSegmentation"),
        CALIBRATION("Calibration", "qupath.ext.citools.WorkflowCalibration"),
        DECONVOLVE("CI Deconvolve", "qupath.ext.cideconvolve.WorkflowDeconvolution"),
        UNMIX("CI Spectral Unmixing", "qupath.ext.cispectralunmixing.WorkflowUnmixing"),
        SPOT_DETECTION("Spot Detection", "qupath.ext.ciworkflow.WorkflowSpots$Detection"),
        SPOT_TRACKING("Spot Tracking", "qupath.ext.ciworkflow.WorkflowSpots$Tracking"),
        CHANNEL_THRESHOLD("Single Channel Threshold", "qupath.ext.ciworkflow.WorkflowThreshold"),
        PIXELS("CI Pixel Classifier", "qupath.ext.cipixel.WorkflowPixels"),
        OBJECT_CLASSIFIER("CI Object Classifier", "qupath.ext.ciobjects.WorkflowObjects"),
        TRACKASTRA("CI Trackastra", "qupath.ext.citrack.WorkflowTracking"),
        MEASURE_FRAMES("Measure Frames", "qupath.ext.ciworkflow.WorkflowMeasureFrames"),
        COMPARE_SEGMENTATIONS("Compare Segmentations", "qupath.ext.ciworkflow.WorkflowCompareSegmentations"),
        PLATE_ANALYSIS("Plate Analysis", "qupath.ext.cianalysis.WorkflowPlateAnalysis"),
        TRACK_ANALYSIS("Track Analysis", "qupath.ext.cianalysis.WorkflowTrackAnalysis"),
        MEASURE_OBJECTS("Measurements", "qupath.ext.ciworkflow.WorkflowMeasureObjects"),
        @com.google.gson.annotations.SerializedName(value = "EXTRA_MEASUREMENTS", alternate = {"SPATIAL_MEASUREMENTS"})
        EXTRA_MEASUREMENTS("Extra Measurements", "qupath.ext.ciworkflow.WorkflowExtraMeasurements"),
        FILTER_OBJECTS("Filter and Label Objects", "qupath.ext.ciworkflow.WorkflowFilterObjects"),
        GROOVY("QuPath Script", "qupath.ext.ciworkflow.WorkflowGroovy"),
        ANALYSIS("CI Analysis", "qupath.ext.cianalysis.WorkflowAnalysis"),
        INTERACTIVE_ANALYSIS("Interactive Analysis", "qupath.ext.cianalysis.WorkflowInteractiveAnalysis"),
        EXPORT("Export", "qupath.ext.cianalysis.ProjectExport"),
        SAVE_RESULTS("Save Results", "qupath.ext.cianalysis.SaveResults"),
        OMERO_RESULTS("Send to OMERO", "qupath.ext.ciomero.WorkflowOmeroResults");
        final String label;
        final String adapter;
        Kind(String label, String adapter) { this.label = label; this.adapter = adapter; }
        List<Port> inputs() {
            return switch (this) {
                case INPUT, HCS_PLATE -> List.of();
                case SPOT_TRACKING, TRACKASTRA, COMPARE_SEGMENTATIONS -> List.of(Port.OBJECTS);
                case SPOT_DETECTION -> List.of(Port.IMAGES, Port.MEASUREMENTS);
                case PLATE_ANALYSIS -> List.of(Port.MEASUREMENTS);
                case TRACK_ANALYSIS -> List.of(Port.RESULTS, Port.MEASUREMENTS);
                case SAVE_RESULTS, OMERO_RESULTS -> List.of(Port.RESULTS);
                case ANALYSIS -> List.of(Port.IMAGES, Port.OBJECTS, Port.MEASUREMENTS, Port.RESULTS);
                case EXPORT, OBJECT_CLASSIFIER, GROOVY, MEASURE_OBJECTS, EXTRA_MEASUREMENTS, FILTER_OBJECTS, INTERACTIVE_ANALYSIS ->
                        List.of(Port.IMAGES, Port.OBJECTS, Port.MEASUREMENTS);
                case IMAGE_PREPARATION, HCS_PLATE_QUALITY, CONFLUENCE -> List.of(Port.IMAGES, Port.OBJECTS);
                default -> List.of(Port.IMAGES);
            };
        }
        List<Port> outputs() {
            return switch (this) {
                case ANALYSIS, INTERACTIVE_ANALYSIS, PLATE_ANALYSIS, TRACK_ANALYSIS, COMPARE_SEGMENTATIONS -> List.of(Port.RESULTS);
                case MEASURE_FRAMES -> List.of(Port.MEASUREMENTS);
                case TRACKASTRA -> List.of(Port.OBJECTS, Port.MEASUREMENTS, Port.RESULTS);
                case CONFLUENCE -> List.of(Port.IMAGES, Port.RESULTS);
                case EXPORT, SAVE_RESULTS, OMERO_RESULTS -> List.of();
                case HCS_PLATE -> List.of(Port.IMAGES, Port.OBJECTS);
                case CHANNEL_THRESHOLD -> List.of(Port.IMAGES, Port.OBJECTS);
                case PIXELS -> List.of(Port.IMAGES, Port.OBJECTS, Port.MEASUREMENTS);
                case SPOT_DETECTION, SPOT_TRACKING, WATERSHED, SEGMENTATION, OBJECT_CLASSIFIER, MEASURE_OBJECTS, EXTRA_MEASUREMENTS, FILTER_OBJECTS ->
                        List.of(Port.OBJECTS, Port.MEASUREMENTS);
                case GROOVY -> List.of(Port.IMAGES, Port.OBJECTS, Port.MEASUREMENTS);
                default -> List.of(Port.IMAGES);
            };
        }
        String category() {
            return switch (this) {
                case INPUT, HCS_PLATE -> "input";
                case CALIBRATION, IMAGE_CHECK, HCS_PLATE_QUALITY, IMAGE_PREPARATION, DRIFT_CORRECTION, DENOISE, DECONVOLVE, UNMIX -> "prepare";
                case SPOT_DETECTION, WATERSHED, SEGMENTATION, PIXELS, CHANNEL_THRESHOLD, OBJECT_CLASSIFIER, FILTER_OBJECTS -> "segment";
                case SPOT_TRACKING, TRACKASTRA, MEASURE_OBJECTS, MEASURE_FRAMES, EXTRA_MEASUREMENTS -> "measure";
                case GROOVY -> "script";
                case ANALYSIS, INTERACTIVE_ANALYSIS, CONFLUENCE, PLATE_ANALYSIS, TRACK_ANALYSIS, COMPARE_SEGMENTATIONS -> "analysis";
                case SAVE_RESULTS, EXPORT, OMERO_RESULTS -> "export";
            };
        }

        boolean offersRetention(){return this==HCS_PLATE || producesProjectImages();}
        boolean producesProjectImages() { return this == DRIFT_CORRECTION || this == DENOISE || this == DECONVOLVE || this == UNMIX || this == IMAGE_PREPARATION; }
        boolean isSource() { return this == INPUT || this == HCS_PLATE; }
        boolean analysisArchive() {
            return this == ANALYSIS || this == INTERACTIVE_ANALYSIS || this == COMPARE_SEGMENTATIONS
                    || this == PLATE_ANALYSIS || this == TRACK_ANALYSIS;
        }
        boolean analysisSettings() {
            return this == INTERACTIVE_ANALYSIS || this == PLATE_ANALYSIS || this == TRACK_ANALYSIS;
        }
        boolean canBypass() { return !isSource() && !analysisArchive() && this != MEASURE_FRAMES && this != EXPORT && this != SAVE_RESULTS; }
        String extensionMenu() {
            return switch (this) {
                case HCS_PLATE, HCS_PLATE_QUALITY -> "CI HCS";
                case CALIBRATION -> "CI Tools";
                case SEGMENTATION -> "CI Deep Learning Segmentation";
                case ANALYSIS, INTERACTIVE_ANALYSIS, PLATE_ANALYSIS, TRACK_ANALYSIS, COMPARE_SEGMENTATIONS, EXPORT, SAVE_RESULTS -> "CI Analysis";
                case OMERO_RESULTS -> "CI OMERO";
                case TRACKASTRA, DRIFT_CORRECTION, DENOISE, DECONVOLVE, UNMIX, PIXELS, OBJECT_CLASSIFIER, CONFLUENCE -> label;
                default -> null;
            };
        }
        @Override public String toString() { return label; }
    }

    record Step(String id, Kind kind, double x, double y, JsonObject settings, boolean bypass) {
        Step(String id, Kind kind, double x, double y, JsonObject settings) {
            this(id, kind, x, y, settings, false);
        }
        Step {
            Objects.requireNonNull(kind, "Step kind");
            if (id == null || !id.matches("[a-zA-Z0-9_-]{1,60}") || !Double.isFinite(x) || !Double.isFinite(y) || x < 0 || y < 0 || x > 8000 || y > 8000)
                throw new IllegalArgumentException("Invalid workflow step.");
            if (bypass && !kind.canBypass())
                throw new IllegalArgumentException("This step does not support bypass.");
            settings = settings == null ? new JsonObject() : settings.deepCopy();
            if (kind == Kind.MEASURE_OBJECTS && (settings.has("shapeFeatures") || settings.has("intensityStatistics"))) {
                settings = Workflow.JSON.toJsonTree(WorkflowMeasureObjects.settings(settings)).getAsJsonObject();
            }
            if (kind == Kind.OMERO_RESULTS) {
                for (var key : List.of("zarr", "annotations", "detections", "rois", "dataset", "shared", "relative", "roiImage"))
                    settings.remove(key);
            }
        }

        static Step create(String id, Kind kind, double x, double y) {
            return new Step(id, kind, x, y, null).withRetentionDefault(false);
        }

        Step withRetentionDefault(boolean keep) {
            if (!kind.offersRetention() || settings.has(KEEP_OUTPUT)) return this;
            var copy = settings.deepCopy();
            copy.addProperty(KEEP_OUTPUT, keep);
            return new Step(id, kind, x, y, copy, bypass);
        }

        JsonObject adapterSettings() {
            if (!settings.has(KEEP_OUTPUT)) return settings;
            var copy = settings.deepCopy();
            copy.remove(KEEP_OUTPUT);
            return copy;
        }

        boolean importsHcsCells() {
            return kind == Kind.HCS_PLATE && settings.get("importCells") instanceof JsonPrimitive value
                    && value.isBoolean() && value.getAsBoolean();
        }

        List<Port> outputs() {
            return kind == Kind.HCS_PLATE && !importsHcsCells() ? List.of(Port.IMAGES) : kind.outputs();
        }

        boolean needsSettings() {
            if (bypass || !adapterSettings().isEmpty()) return false;
            return switch (kind) {
                case SPOT_DETECTION, SPOT_TRACKING, INPUT, DENOISE, SAVE_RESULTS, HCS_PLATE_QUALITY, CONFLUENCE,
                        INTERACTIVE_ANALYSIS, MEASURE_OBJECTS, EXTRA_MEASUREMENTS, MEASURE_FRAMES,
                        TRACK_ANALYSIS, COMPARE_SEGMENTATIONS, DRIFT_CORRECTION -> false;
                default -> true;
            };
        }

        boolean keepOutputInProject() {
            // Older saved steps without this key implicitly kept their entries.
            var value = settings.get(KEEP_OUTPUT);
            return value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean() || value.getAsBoolean();
        }
    }

    record Link(String source, String target, Port port) {
        Link(String source, String target) { this(source, target, Port.IMAGES); }
        Link { port = port == null ? Port.IMAGES : port; }
    }

    Workflow {
        if (version != 1 || steps == null || links == null || steps.size() > 40 || links.size() > 150)
            throw new IllegalArgumentException("Unsupported or oversized workflow.");
        steps = List.copyOf(steps);
        // Earlier workflows used the image port to pass a segmented entry to Analysis.
        // The same entry now travels through the measurements port.
        if (new HashSet<>(links).size() != links.size())
            throw new IllegalArgumentException("Duplicate workflow connection.");
        var nodes = steps;
        links = links.stream().map(link -> {
            var source = lookup(nodes, link.source());
            var target = lookup(nodes, link.target());
            return link.port() == Port.IMAGES && source.kind() == Kind.SEGMENTATION && target.kind() == Kind.ANALYSIS
                    ? new Link(link.source(), link.target(), Port.MEASUREMENTS) : link;
        }).filter(link -> {
            // Older Send to OMERO steps also had image and object inputs.
            return lookup(nodes, link.target()).kind() != Kind.OMERO_RESULTS
                    || (link.port() != Port.IMAGES && link.port() != Port.OBJECTS);
        }).distinct().toList();
        var ids = new HashSet<String>();
        if (steps.stream().noneMatch(step -> step.kind().isSource())
                || steps.stream().filter(step -> step.kind() == Kind.INPUT).count() > 1
                || steps.stream().anyMatch(step -> !ids.add(step.id())))
            throw new IllegalArgumentException("The workflow needs an image source, at most one Project images step, and unique steps.");
        sort(steps, links);
        editor=editor==null ? new CanvasLayout() : editor.retain(steps,links);
    }

    List<Step> order() {
        issues().values().stream().flatMap(List::stream).filter(issue -> issue.level().equals("error"))
                .findFirst().ifPresent(issue -> { throw new IllegalArgumentException(issue.message()); });
        return sort(steps, links);
    }

    List<String> layoutOrder() {
        var ordered = new ArrayList<Step>();
        steps.stream().filter(step -> step.kind().isSource()).forEach(ordered::add);
        steps.stream().filter(step -> !step.kind().isSource()).forEach(ordered::add);
        return sort(ordered, links).stream().map(Step::id).toList();
    }

    Map<String, List<Issue>> issues() {
        return issues(kind -> true);
    }

    Map<String, List<Issue>> issues(java.util.function.Predicate<Kind> available) {
        return inspect(available, new HashMap<>());
    }

    Map<String,List<Issue>> inspect(java.util.function.Predicate<Kind> available, Map<String,EnumSet<Port>> ports) {
        var result = new LinkedHashMap<String, List<Issue>>();
        var segmented = new HashSet<String>();
        var spotSets = new HashSet<String>();
        var incoming = links.stream().collect(java.util.stream.Collectors.groupingBy(Link::target));
        for (var step : sort(steps, links)) {
            var id = step.id();
            var input = incoming.getOrDefault(id, List.of());
            var output = EnumSet.noneOf(Port.class);
            var nodeIssues = new ArrayList<Issue>();
            if (!available.test(step.kind())) {
                nodeIssues.add(new Issue(step.bypass() ? "warning" : "error",
                        WorkflowRun.missingExtension(step.kind())));
            }
            if (!step.kind().isSource() && input.isEmpty()) {
                var message = step.kind() == Kind.OMERO_RESULTS
                        ? "Connect Results from CI Analysis to Send to OMERO."
                        : "Connect an input for " + step.kind().label + ".";
                nodeIssues.add(new Issue("error", message));
            }
            if (step.kind().isSource() && links.stream().noneMatch(link -> link.source().equals(id))) {
                nodeIssues.add(new Issue("error", "Connect " + step.kind().label + " to a processing step."));
            }
            if (step.kind() == Kind.HCS_PLATE && step.adapterSettings().isEmpty())
                nodeIssues.add(new Issue("error", "Choose a plate and select wells in HCS Plate settings."));
            if (step.kind() == Kind.INPUT) {
                try {
                    WorkflowImageObjects.Options.read(step.settings());
                } catch (IllegalArgumentException error) {
                    nodeIssues.add(new Issue("error", error.getMessage()));
                }
            }
            if(step.kind()==Kind.HCS_PLATE && separateFields() && (has(Kind.INPUT)||step.keepOutputInProject()))
                nodeIssues.add(new Issue("error","Use the same field storage for all plates. Keep fields in the project when combining plate and project sources."));
            if (step.settings().has(KEEP_OUTPUT)) {
                var retention = step.settings().get(KEEP_OUTPUT);
                if (!step.kind().offersRetention())
                    nodeIssues.add(new Issue("error", "Only steps that create project images can set " + KEEP_OUTPUT + "."));
                else if (!retention.isJsonPrimitive() || !retention.getAsJsonPrimitive().isBoolean())
                    nodeIssues.add(new Issue("error", KEEP_OUTPUT + " must be true or false."));
            }
            for (var link : input) {
                var producer = step(link.source());
                if (!step.kind().inputs().contains(link.port()) || !ports.get(link.source()).contains(link.port())) {
                    nodeIssues.add(new Issue("error", connectionProblem(step, producer, link.port())));
                } else if (step.kind() == Kind.OMERO_RESULTS && producer.kind() != Kind.ANALYSIS) {
                    nodeIssues.add(new Issue("error", "Connect Results from CI Analysis to Send to OMERO."));
                }
                if (segmented.contains(link.source())) segmented.add(id);
            }
            if (!step.bypass() && DataConnections.needsMeasurement(step) && !input.isEmpty()
                    && input.stream().noneMatch(l -> ports.get(l.source()).contains(Port.MEASUREMENTS))
                    && input.stream().noneMatch(l -> l.port()==Port.MEASUREMENTS)) {
                nodeIssues.add(new Issue("warning", "Check that the filter measurement exists on the routed objects. "
                        + "No connected source declares active measurements."));
            }
            if (step.kind() == Kind.COMPARE_SEGMENTATIONS && (input.size()!=2 ||
                    input.stream().anyMatch(edge -> edge.port()!=Port.OBJECTS || step(edge.source()).bypass()
                            || !Set.of(Kind.SEGMENTATION,Kind.PIXELS,Kind.CHANNEL_THRESHOLD,Kind.WATERSHED).contains(step(edge.source()).kind()))))
                nodeIssues.add(new Issue("error", "Compare Segmentations needs two active sources from segmentation, pixel classification, single-channel thresholding or watershed."));
            if (step.kind() == Kind.TRACK_ANALYSIS) {
                var results = input.stream().filter(edge -> edge.port()==Port.RESULTS).map(edge -> step(edge.source()).kind()).toList();
                if (java.util.Collections.frequency(results,Kind.TRACKASTRA)!=1 ||
                        java.util.Collections.frequency(results,Kind.CONFLUENCE)>1 ||
                        results.stream().anyMatch(k -> k!=Kind.TRACKASTRA && k!=Kind.CONFLUENCE))
                    nodeIssues.add(new Issue("error", "Connect Results from one CI Trackastra step and optionally one CI Confluence step."));
                boolean shape = step.settings().get("shape") instanceof JsonPrimitive p && p.getAsBoolean();
                boolean signal = step.settings().get("signal") instanceof JsonPrimitive p && !p.getAsString().isBlank();
                if ((shape || signal) && input.stream().noneMatch(edge -> edge.port()==Port.MEASUREMENTS))
                    nodeIssues.add(new Issue("error", "Connect Measurements to include object shape or a signal in Track Analysis."));
            }
            if (step.bypass()) {
                for (var link : input)
                    if (ports.get(link.source()).contains(link.port()) && step.kind().outputs().contains(link.port()))
                        output.add(link.port());
            } else {
                output.addAll(step.outputs());
                try {
                    switch (step.kind()) {
                        case SPOT_DETECTION, SPOT_TRACKING -> {
                            var cfg=WorkflowSpots.settings(step.settings(),step.kind()==Kind.SPOT_TRACKING);
                            if(!spotSets.add(step.kind().name()+":"+WorkflowSpots.prefix(cfg)))
                                throw new IllegalArgumentException("Use a separate spot set for each detection and tracking branch.");
                            if(step.kind()==Kind.SPOT_TRACKING){
                                if(input.size()!=1 || step(input.getFirst().source()).kind()!=Kind.SPOT_DETECTION)
                                    throw new IllegalArgumentException("Connect Objects from a single Spot Detection step.");
                                var source=WorkflowSpots.settings(step(input.getFirst().source()).settings(),false);
                                for(var key:List.of("prefix","framePrefix","channel","frames")){
                                    if(!source.get(key).equals(cfg.get(key)))throw new IllegalArgumentException("Match "+key+" to Spot Detection.");
                                }
                            }
                        }
                        case CHANNEL_THRESHOLD -> {
                            if(!step.settings().isEmpty())WorkflowThreshold.validateRunSettings(step.settings());
                        }
                        case WATERSHED -> WorkflowWatershed.validate(step.settings());
                        case GROOVY -> WorkflowGroovy.settings(step.settings());
                        case MEASURE_OBJECTS -> WorkflowMeasureObjects.settings(step.settings());
                        case MEASURE_FRAMES -> WorkflowMeasureFrames.validate(step.settings());
                        case COMPARE_SEGMENTATIONS -> WorkflowCompareSegmentations.validate(step.settings());
                        case EXTRA_MEASUREMENTS -> WorkflowExtraMeasurements.settings(step.settings());
                        case FILTER_OBJECTS -> WorkflowFilterObjects.validate(step.settings());
                        default -> {}
                    }
                } catch (RuntimeException error) {
                    nodeIssues.add(new Issue("error", Objects.toString(error.getMessage(), "Invalid settings for " + step.kind().label)));
                }
                if ((step.kind() == Kind.SEGMENTATION || step.kind() == Kind.PIXELS || step.kind() == Kind.WATERSHED) && !measurements(step))
                    output.remove(Port.MEASUREMENTS);
                if (step.kind()==Kind.SPOT_DETECTION || step.kind()==Kind.SPOT_TRACKING || step.importsHcsCells() || step.kind()==Kind.CHANNEL_THRESHOLD || step.kind() == Kind.WATERSHED || step.kind() == Kind.SEGMENTATION || step.kind() == Kind.PIXELS
                        || step.kind() == Kind.TRACKASTRA || step.kind() == Kind.OBJECT_CLASSIFIER
                        || step.kind() == Kind.MEASURE_OBJECTS || step.kind() == Kind.MEASURE_FRAMES || step.kind() == Kind.EXTRA_MEASUREMENTS
                        || step.kind() == Kind.FILTER_OBJECTS) segmented.add(id);
                if (step.kind().producesProjectImages() && segmented.contains(id)) {
                    nodeIssues.add(new Issue("warning", "This step creates a new image after objects were generated. Run it earlier if you need those objects downstream."));
                }
            }
            ports.put(id, output);
            result.put(id, List.copyOf(new LinkedHashSet<>(nodeIssues)));
        }
        return result;
    }

    private static String connectionProblem(Step target, Step source, Port port) {
        if (source.bypass() && source.kind().outputs().contains(port))
            return source.kind().label + " is bypassed. Enable it or connect an upstream " + display(port) + " output.";
        if (port == Port.MEASUREMENTS && source.kind() == Kind.WATERSHED && !measurements(source))
            return "Enable Make measurements in Watershed Cell Detection.";
        if (port == Port.MEASUREMENTS && target.kind().inputs().contains(port)
                && !source.bypass() && (source.kind() == Kind.SEGMENTATION || source.kind() == Kind.PIXELS)
                && !measurements(source))
            return "Enable shape and intensity measurements in " + source.kind().label + " to use its Measurements output.";
        if (port == Port.OBJECTS && source.kind() == Kind.HCS_PLATE && !source.importsHcsCells())
            return "Enable Import segmentation labels in HCS Plate settings to use its Objects output.";
        return source.kind().label + " does not supply " + display(port)
                + " to " + target.kind().label + ". Check the output and the connection.";
    }

    private static boolean measurements(Step step) {
        if (step.kind() == Kind.WATERSHED)
            return !step.settings().has("makeMeasurements") || (step.settings().get("makeMeasurements") instanceof JsonPrimitive flag && flag.getAsBoolean());
        var engine = step.settings().get("engine");
        if (step.kind() == Kind.SEGMENTATION && engine != null && engine.isJsonPrimitive()
                && "SPOTIFLOW".equals(engine.getAsString())) return true;
        var value = step.settings().get("measurements");
        return value == null ? step.kind() == Kind.SEGMENTATION && !step.settings().isEmpty()
                : value.isJsonPrimitive() && value.getAsBoolean();
    }

    private static String display(Port port) {
        return switch (port) {
            case IMAGES -> "images";
            case OBJECTS -> "annotations and detections";
            case MEASUREMENTS -> "measurements";
            case RESULTS -> "results";
        };
    }

    boolean has(Kind kind) { return steps.stream().anyMatch(step -> step.kind() == kind); }

    Step step(String id) { return lookup(steps, id); }

    private static Step lookup(List<Step> steps, String id) {
        return steps.stream().filter(step -> step.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow step."));
    }

    /** Stable topological order. Process the earliest ready card in JSON order. */
    private static List<Step> sort(List<Step> steps, List<Link> links) {
        var index = new HashMap<String,Integer>();
        var next = new ArrayList<List<Integer>>(steps.size());
        for (int i=0; i<steps.size(); i++) {
            index.put(steps.get(i).id(), i);
            next.add(new ArrayList<>());
        }
        int[] pending = new int[steps.size()];
        for (var link : links) {
            int target = index.get(link.target());
            next.get(index.get(link.source())).add(target);
            pending[target]++;
        }
        var ready = new PriorityQueue<Integer>();
        for (int i=0; i<pending.length; i++) if (pending[i]==0) ready.add(i);
        var ordered = new ArrayList<Step>(steps.size());
        while (!ready.isEmpty()) {
            int i = ready.remove();
            ordered.add(steps.get(i));
            for (int target : next.get(i)) if (--pending[target]==0) ready.add(target);
        }
        if (ordered.size()!=steps.size()) throw new IllegalArgumentException("Workflow connections cannot form a cycle.");
        return List.copyOf(ordered);
    }

    // MCP can submit partial settings. Preserve saved choices on matching steps.
    Workflow withRetentionDefaults(Workflow previous) {
        var retained = new HashMap<String, Step>();
        if (previous != null) previous.steps.forEach(step -> retained.put(step.id(), step));
        var updated = steps.stream().map(step -> {
            var old = retained.get(step.id());
            return step.withRetentionDefault(old != null && old.kind() == step.kind() && old.keepOutputInProject());
        }).toList();
        return new Workflow(version, updated, links, editor);
    }

    static Workflow example() {
        return new Workflow(1, List.of(
                Step.create("images", Kind.INPUT, 25, 85), Step.create("denoise", Kind.DENOISE, 263, 85),
                Step.create("segment", Kind.SEGMENTATION, 501, 85), Step.create("analysis", Kind.ANALYSIS, 739, 85)),
                List.of(new Link("images", "denoise"), new Link("denoise", "segment"), new Link("segment", "analysis", Port.MEASUREMENTS)));
    }

    static Path projectDirectory(Path project) throws java.io.IOException {
        var root = (Files.isDirectory(project) ? project : project.getParent()).toRealPath();
        var dir = root.resolve("ci-workflows");
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(dir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.toRealPath().getParent().equals(root))
            throw new java.io.IOException("ci-workflows must be a regular folder beside the project.");
        return dir;
    }

    static Path file(Path project, String name) throws java.io.IOException {
        if (name == null || !name.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N} _.-]{0,79}")
                || name.endsWith(".") || name.endsWith(" "))
            throw new IllegalArgumentException("Use a workflow filename without directories.");
        if (!name.endsWith(".json")) name += ".json";
        var file = projectDirectory(project).resolve(name);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new java.io.IOException("The workflow must be a regular JSON file.");
        return file;
    }

    static Workflow read(Path project, String name) throws java.io.IOException {
        return read(file(project, name));
    }

    static Workflow read(Path path) throws java.io.IOException {
        if (!Files.isRegularFile(path) || Files.size(path) > 1024 * 1024) throw new java.io.IOException("Workflow JSON is too large.");
        return Objects.requireNonNull(JSON.fromJson(Files.readString(path), Workflow.class), "Empty workflow JSON.");
    }

    void save(Path project, String name) throws java.io.IOException {
        var path = file(project, name);
        var contents = JSON.toJson(this);
        if (contents.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1024 * 1024)
            throw new java.io.IOException("Workflow JSON is too large.");
        var temp = Files.createTempFile(path.getParent(), ".workflow-", ".tmp");
        try {
            Files.writeString(temp, contents);
            try { Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
