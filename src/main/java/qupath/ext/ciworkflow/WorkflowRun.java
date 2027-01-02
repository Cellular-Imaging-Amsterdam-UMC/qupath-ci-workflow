package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.application.Platform;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.*;

final class WorkflowRun {
    record Progress(String state, double fraction, String message, long etaSeconds) {}
    private record OutputCleanup(int removed, int retainedWithEdits) {
        String summary() {
            var detail = removed == 1 ? "Removed 1 temporary project image." : "Removed " + removed + " temporary project images.";
            if (retainedWithEdits > 0) detail += " Kept " + retainedWithEdits + " open with unsaved edits.";
            return detail;
        }
    }
    private final QuPathGUI gui;
    private final Project<BufferedImage> project;
    private final Workflow workflow;
    private Project<BufferedImage> fields;
    private QuPathGUI processingGui(){return fields==null?gui:null;}
    private Project<BufferedImage> processingProject(){return fields==null?project:fields;}
    private final String workflowName;
    private final List<ProjectImageEntry<BufferedImage>> input;
    private final Runnable changed;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean updatePending = new AtomicBoolean();
    private final Map<String, Progress> states = new LinkedHashMap<>();
    private final List<Workflow.Step> order;
    private final Map<String, Path> analysisResults = new LinkedHashMap<>();
    private final Map<String, Path> qualityResults = new LinkedHashMap<>();
    private final Map<String, List<ProjectImageEntry<BufferedImage>>> interactiveInputs = new LinkedHashMap<>();
    private final Map<String, Path> earlierArchives = new LinkedHashMap<>();
    private final boolean analysisOnly;
    private Path output;
    private volatile String state = "Running";
    private String message = "";
    private String stoppedAt;
    private OutputCleanup outputCleanup;
    private long lastUpdate;
    private final Map<String,Long> stepStart=new HashMap<>();
    private final Map<String,Long> sampledAt=new HashMap<>();
    private final String runToken=UUID.randomUUID().toString();
    private String errorDetail;
    private final RunStats stats=new RunStats();
    private final List<String> originalSelection;
    private final String originRun;
    private volatile ScriptMeasurements measurements;
    static List<String> selection(List<ProjectImageEntry<BufferedImage>> entries){
        return entries.stream().map(e->e.getID()+"|"+e.getImageName()+"|"+ImageGroups.name(e)).toList();
    }
    boolean matchesGraph(Workflow graph) {
        return workflow.links().equals(graph.links()) && workflow.steps().size()==graph.steps().size()
                && workflow.steps().stream().allMatch(step -> graph.steps().stream().anyMatch(now ->
                    now.id().equals(step.id()) && now.kind()==step.kind() && now.settings().equals(step.settings())
                        && now.bypass()==step.bypass()));
    }

    boolean sameSelection(List<ProjectImageEntry<BufferedImage>> current){
        return !workflow.has(Workflow.Kind.INPUT) || originalSelection.equals(selection(current));
    }
    private static List<Object> upstream(Workflow g,String id){
        var ids=g.upstreamIds(id);
        return List.of(g.steps().stream().filter(s->ids.contains(s.id())&&!s.id().equals(id))
                        .map(s->List.of(s.id(),s.kind(),s.adapterSettings(),s.bypass())).toList(),
                g.links().stream().filter(l->ids.contains(l.target())).toList());
    }
    private String measurementRun(){
        if(!originRun.isBlank())return originRun;
        return output==null?"":output.getFileName().toString();
    }
    boolean canUseName(String name) {
        return measurements==null || measurements.forName(name);
    }

    boolean usesAny(Set<Path> folders) {
        return measurements!=null && folders.contains(measurements.folder());
    }

    String analysisScope(){
        if (measurements!=null) return measurements.scope();
        return measurementRun()+"\n"+interactiveInputs.values().stream().flatMap(Collection::stream).distinct().limit(5)
                .map(e->e.getImageName()+(ImageGroups.name(e).isBlank()?"":" · "+ImageGroups.name(e)))
                .collect(java.util.stream.Collectors.joining("\n"));
    }
    final PreviewSeries series;
    private BilayersProvenance provenance;
    interface TrialPreview { void accept(Workflow.Step step,Collection<ProjectImageEntry<BufferedImage>> entries,Path archive); }
    TrialPreview trialPreview;
    private void preview(Workflow.Step step,Collection<ProjectImageEntry<BufferedImage>> entries,Path archive) {
        if(gui!=null)series.set(step,entries,archive,false);
        if(trialPreview!=null)trialPreview.accept(step,entries,archive);
    }

    WorkflowRun(QuPathGUI gui, Project<BufferedImage> project, Workflow workflow, String workflowName,
                List<ProjectImageEntry<BufferedImage>> input, Runnable changed) {
        this(gui, project, workflow, workflowName, input, changed, null);
    }

    WorkflowRun(QuPathGUI gui, Project<BufferedImage> project, Workflow workflow, String workflowName,
                List<ProjectImageEntry<BufferedImage>> input, Runnable changed, WorkflowRun previous) {
        this(gui,project,workflow,workflowName,input,changed,previous,previous==null?null:previous.measurements);
    }

    WorkflowRun(QuPathGUI gui, Project<BufferedImage> project, Workflow workflow, String workflowName,
                List<ProjectImageEntry<BufferedImage>> input, Runnable changed, WorkflowRun previous,
                ScriptMeasurements snapshots) {
        this.gui = gui; this.project = project; this.workflow = workflow;
        this.input = List.copyOf(input); this.changed = changed;
        this.workflowName = WorkflowRunDirectory.name(workflowName);
        series=new PreviewSeries(workflow,changed);
        analysisOnly = previous != null || snapshots != null;
        measurements = snapshots;
        originalSelection=previous!=null?previous.originalSelection:selection(this.input);
        originRun=previous!=null?previous.measurementRun():snapshots!=null?snapshots.folder().getFileName().toString():"";
        if (snapshots!=null && (!snapshots.selection().equals(originalSelection)
                || !snapshots.forName(this.workflowName)))
            throw new IllegalArgumentException("The saved measurement inputs belong to another selection or workflow.");
        var ordered = workflow.order();
        if (analysisOnly) {
            var rerun = new HashSet<String>();
            for (var step : ordered) {
                if (snapshots!=null && snapshots.eligible(workflow,step)) {
                    rerun.add(step.id());
                    continue;
                }
                if (previous==null || !previous.canReuseAnalysis(workflow,step)) continue;
                interactiveInputs.put(step.id(), previous.interactiveInputs(workflow, step.id()));
                rerun.add(step.id());
            }
            if (rerun.isEmpty()) throw new IllegalArgumentException("Configure an analysis step with inputs from the last run.");
            order = ordered.stream().filter(step -> rerun.contains(step.id()) ||
                    step.kind() == Workflow.Kind.SAVE_RESULTS && workflow.links().stream()
                            .anyMatch(link -> link.target().equals(step.id()) && rerun.contains(link.source()))).toList();
            if (snapshots!=null) earlierArchives.putAll(snapshots.archives());
            if (previous!=null) synchronized (previous) {
                earlierArchives.putAll(previous.earlierArchives);
                earlierArchives.putAll(previous.analysisResults);
            }
            rerun.forEach(earlierArchives::remove);
        } else {
            order = ordered;
            if (workflow.has(Workflow.Kind.INPUT) && input.isEmpty())
                throw new IllegalArgumentException("Choose one or more project images.");
        }
        for (var step : order) {
            if (step.kind() != Workflow.Kind.INPUT && !step.bypass()) {
                if (!available(step.kind(), gui)) throw new IllegalStateException(missingExtension(step.kind()));
                adapter(step.kind());
                var problem = settingsProblem(step);
                if (problem != null) throw new IllegalArgumentException(step.kind().label + " · " + problem);
            }
            states.put(step.id(), new Progress("Waiting", 0, "", -1));
        }
    }

    void start() { Thread.ofVirtual().name("ci-workflow-run").start(this::execute); }
    boolean running() { return "Running".equals(state); }
    void cancel() { cancelled.set(true); }

    synchronized JsonObject snapshot() {
        var json = new JsonObject();
        json.addProperty("state", state);
        json.add("metrics",stats.snapshot());
        json.addProperty("workflowName", workflowName);
        if (analysisOnly) json.addProperty("analysisOnly", true);
        json.addProperty("message", message);
        if (stoppedAt != null) json.addProperty("step", stoppedAt);
        json.addProperty("overall", states.values().stream().mapToDouble(Progress::fraction).average().orElse(0));
        if (output != null) json.addProperty("output", output.toString());
        json.addProperty("token",runToken);
        var steps=Workflow.JSON.toJsonTree(states).getAsJsonObject();
        long now=System.nanoTime();
        for(var item:states.entrySet()){
            var id=item.getKey();
            var data=steps.getAsJsonObject(id);
            if("Running".equals(item.getValue().state())){
                data.addProperty("elapsedSeconds",Math.max(0,now-stepStart.getOrDefault(id,now))/1_000_000_000L);
                long eta=item.getValue().etaSeconds()-(now-sampledAt.getOrDefault(id,now))/1_000_000_000L;
                data.addProperty("etaSeconds",eta>0?eta:-1);
            }
            if(errorDetail!=null && id.equals(stoppedAt))data.addProperty("errorDetail",errorDetail);
        }
        json.add("steps",steps);
        var results = new LinkedHashSet<>(analysisResults.keySet());
        results.addAll(qualityResults.keySet());
        json.add("results", Workflow.JSON.toJsonTree(results));
        if (outputCleanup != null) json.add("outputCleanup", Workflow.JSON.toJsonTree(outputCleanup));
        return json;
    }

    private void check() {
        if (cancelled.get()) throw new CancellationException("Workflow stopped.");
    }

    private void execute() {
        String current = null;
        var exportFolders = new ArrayList<Path>();
        var runInputs = new LinkedHashMap<String, ProjectImageEntry<BufferedImage>>();
        var temporaryOutputs = new LinkedHashMap<String, ProjectImageEntry<BufferedImage>>();
        var animation = new AnimationRecord();
        var started = java.time.Instant.now();
        String outcome = "Finished";
        String summary = analysisOnly ? "Analysis completed using measurements from the previous run." : "Workflow completed.";
        try {
            synchronized (this) {
                output = WorkflowRunDirectory.create(project.getPath(), workflowName, started);
                Files.writeString(output.resolve("workflow.json"), Workflow.JSON.toJson(workflow));
                if(analysisOnly)Files.writeString(output.resolve("analysis-only.txt"),"Measurements from run "+originRun+"\n"+String.join("\n",originalSelection));
            }
            if(trialPreview==null && (provenance==null || HeadlessWorkflow.animate()))animation.start(output);
            if(analysisOnly) input.forEach(entry -> runInputs.put(entry.getID(),entry));
            if(workflow.separateFields()){
                fields=WorkflowRunDirectory.fieldProject(project.getPath(),workflowName,true);
                if(fields==null)throw new java.io.IOException("Cannot open the workflow field project.");
            }
            var comparisons = new WorkflowCompareSegmentations.Snapshots(workflow);
            var outputs = new HashMap<String, List<ProjectImageEntry<BufferedImage>>>();
            var plateSteps = new java.util.HashSet<String>();
            var specific = new HashMap<String, Map<Workflow.Port,List<ProjectImageEntry<BufferedImage>>>>();
            for (var step : order) {
                check();
                current = step.id();
                synchronized(this){stepStart.put(current,System.nanoTime());}
                stats.begin(step);
                if(step.kind().isSource())stats.beginAdapter();
                if (step.kind() == Workflow.Kind.INPUT) {
                    var cleanup = WorkflowImageObjects.Options.read(step.settings());
                    int autosaved = 0;
                    if (gui != null && !analysisOnly) {
                        progress(current, "Running", 0, "Checking open inputs for unsaved changes", -1);
                        autosaved = WorkflowImageObjects.autosaveInputs(gui, project, input, cancelled::get);
                        check();
                        if (autosaved > 0) stats.number("autosavedImages", autosaved);
                    }
                    var detail = input.size() + (input.size() == 1 ? " image" : " images");
                    if (cleanup.enabled()) {
                        var id = current;
                        progress(id, "Running", 0, "Clearing objects on the selected images", -1);
                        var removed = WorkflowImageObjects.remove(gui, project, input, cleanup, cancelled::get,
                                (fraction, message) -> progress(id, "Running", fraction, message, -1));
                        detail = removed.summary();
                    }
                    if (autosaved > 0) detail += " · Autosaved " + autosaved;
                    ImageGroups.updateObjects(gui, project, input, cancelled::get);
                    input.forEach(entry -> runInputs.putIfAbsent(entry.getID(), entry));
                    outputs.put(current, input);
                    if(provenance!=null)provenance.input(input);
                    animation.capture(step,input,input);
                    stats.record(step,input);
                    preview(step,input,null);
                    progress(current, "Done", 1, detail, 0);
                    continue;
                }
                if (step.kind() == Workflow.Kind.HCS_PLATE) {
                    plateSteps.add(current);
                    var id = current;
                    var folder = Files.createDirectory(output.resolve(id));
                    progress(id, "Running", 0, "Reading selected wells", -1);
                    var sourceSummary = new java.util.concurrent.atomic.AtomicReference<String>();
                    BiConsumer<Double, String> notify = (fraction, detail) -> {
                        if (fraction == 1.0) sourceSummary.set(detail);
                        progress(id, "Running", fraction, detail, -1);
                    };
                    List<ProjectImageEntry<BufferedImage>> fields;
                    if (step.importsHcsCells()) {
                        var source = invokeHcsSource(step, folder, notify);
                        fields = source.get("IMAGES");
                        specific.put(id,Map.of(Workflow.Port.OBJECTS,source.get("OBJECTS")));
                    } else {
                        fields = invoke(step, List.of(), folder, notify);
                    }
                    outputs.put(id, fields);
                    if(provenance!=null)provenance.input(fields);
                    animation.capture(step,fields,fields);
                    stats.record(step,fields);
                    if(step.importsHcsCells())stats.number("objectImages",specific.get(id).get(Workflow.Port.OBJECTS).size());
                    preview(step,fields,null);
                    fields.forEach(entry -> runInputs.putIfAbsent(entry.getID(), entry));
                    var detail = Files.isRegularFile(folder.resolve("hcs-input.json")) && sourceSummary.get() != null
                            ? sourceSummary.get() : fields.size() + " fields selected";
                    if (step.importsHcsCells()) detail += " · " + specific.get(id).get(Workflow.Port.OBJECTS).size() + " with label coverage";
                    progress(id, "Done", 1, detail, 0);
                    continue;
                }
                if (step.kind() == Workflow.Kind.SAVE_RESULTS) {
                    stats.beginAdapter();saveResults(step, exportFolders);
                    continue;
                }
                if (step.kind() == Workflow.Kind.OMERO_RESULTS) {
                    if(step.bypass())progress(step.id(),"Bypassed",1,"Sending to OMERO is off.",0);
                    else {stats.beginAdapter();publishOmero(step, exportFolders);}
                    continue;
                }
                var selected = new LinkedHashMap<String, ProjectImageEntry<BufferedImage>>();
                var forwarded = new java.util.EnumMap<Workflow.Port,LinkedHashMap<String,ProjectImageEntry<BufferedImage>>>(Workflow.Port.class);
                var objectInputs = new LinkedHashSet<String>();
                boolean hasObjectConnection = false;
                var incomingResults = new LinkedHashMap<String, Path>();
                if (analysisOnly) {
                    interactiveInputs.getOrDefault(current, List.of()).forEach(entry -> {
                        selected.putIfAbsent(entry.getID(), entry);
                        runInputs.putIfAbsent(entry.getID(), entry);
                    });
                }
                for (var link : workflow.links()) {
                    if (!link.target().equals(current)) continue;
                    if (plateSteps.contains(link.source())) plateSteps.add(current);
                    if (link.port() == Workflow.Port.RESULTS) {
                        var archive = resultsArchive(link.source());
                        if (archive == null && analysisOnly) archive = earlierArchives.get(link.source());
                        if (archive != null) incomingResults.put(link.source(), archive);
                        continue;
                    }
                    var routed = specific.getOrDefault(link.source(),Map.of())
                            .getOrDefault(link.port(),outputs.getOrDefault(link.source(), List.of()));
                    if (step.bypass()) {
                        var byId = forwarded.computeIfAbsent(link.port(), p -> new LinkedHashMap<>());
                        routed.forEach(entry -> byId.putIfAbsent(entry.getID(), entry));
                    }
                    routed.forEach(entry -> selected.putIfAbsent(entry.getID(), entry));
                    if (link.port() == Workflow.Port.OBJECTS) {
                        hasObjectConnection = true;
                        routed.forEach(entry -> objectInputs.add(entry.getID()));
                    }
                }
                if (analysisOnly && step.kind()==Workflow.Kind.ANALYSIS) {
                    var id=step.id();
                    var archive=measurements.archives().get(id);
                    var sourceStats=RunStats.load(measurements.folder());
                    if (sourceStats!=null && sourceStats.has(id)) {
                        var row=sourceStats.getAsJsonObject(id);
                        if(row.has("received"))stats.number("received",row.get("received").getAsLong());
                    }
                    var required=workflow.links().stream().filter(l -> l.target().equals(id)
                            && l.port()==Workflow.Port.RESULTS).map(Workflow.Link::source).distinct().count();
                    if (incomingResults.size()!=required)
                        throw new IllegalStateException("A connected Results input is missing. Check the upstream analysis.");
                    var folder=Files.createDirectory(output.resolve(id));
                    progress(id,"Running",0,"Reading measurements from "+originRun,-1);
                    stats.beginAdapter();
                    BiConsumer<Double,String> notify=(fraction,detail)->progress(id,"Running",fraction,detail,-1);
                    adapter(step.kind()).getMethod("replay",Project.class,Path.class,Map.class,JsonObject.class,
                            Path.class,BooleanSupplier.class,BiConsumer.class)
                            .invoke(null,project,archive,incomingResults,step.adapterSettings(),folder,
                                    (BooleanSupplier)cancelled::get,notify);
                    stats.endAdapter();
                    check();
                    registerResults(id,folder.resolve("analysis.zip"));
                    var picture=resultsArchive(id);
                    stats.files(folder,picture,step.kind());
                    preview(step,List.of(),picture);
                    progress(id,"Done",1,"Reanalysed saved measurements from "+originRun,-1);
                    continue;
                }
                stats.routed(workflow,step,selected.keySet());
                stats.number("received",selected.size());
                if (selected.isEmpty() && incomingResults.isEmpty()) {
                    stats.record(step,List.of());
                    outputs.put(current, List.of());
                    progress(current, "Skipped", 1, "No input reached this step.", 0);
                    continue;
                }
                if (step.bypass()) {
                    // Preserve port identity. An image-only branch may not inject entries
                    // into the Objects or Measurements output of a bypassed step.
                    var routed = new java.util.EnumMap<Workflow.Port,List<ProjectImageEntry<BufferedImage>>>(Workflow.Port.class);
                    forwarded.forEach((port, entries) -> routed.put(port,List.copyOf(entries.values())));
                    specific.put(current, routed);
                    animation.capture(step,selected.values(),List.copyOf(selected.values()));
                    stats.record(step,selected.values());
                    preview(step,selected.values(),null);
                    progress(current, "Bypassed", 1, selected.size() + " images passed through", 0);
                    continue;
                }
                if (step.kind().analysisSettings()) {
                    synchronized (this) { interactiveInputs.put(current, List.copyOf(selected.values())); }
                    if (step.kind()==Workflow.Kind.INTERACTIVE_ANALYSIS && step.adapterSettings().isEmpty()) {
                        progress(current, "Deferred", 1, "Open Settings to choose a plot.", 0);
                        continue;
                    }
                }
                var id = current;
                long start = System.nanoTime();
                if(gui!=null)series.set(step,selected.values(),null,true);
                progress(id, "Running", 0, "Preparing " + selected.size() + " image(s)", -1);
                var folder = output.resolve(step.id());
                if (step.kind() == Workflow.Kind.EXPORT) exportFolders.add(folder);
                boolean temporary = step.kind().producesProjectImages() && !step.keepOutputInProject();
                var earlierImageIds = temporary ? processingProject().getImageList().stream().map(ProjectImageEntry::getID)
                        .collect(java.util.stream.Collectors.toSet()) : Set.<String>of();
                var settings = step.adapterSettings();
                if (step.kind() == Workflow.Kind.HCS_PLATE_QUALITY || step.kind() == Workflow.Kind.CONFLUENCE && hasObjectConnection) {
                    settings = settings.deepCopy();
                    settings.add("objectInputIds", Workflow.JSON.toJsonTree(objectInputs));
                }
                BiConsumer<Double, String> notify = (fraction, detail) -> {
                    if(gui!=null)series.progress(id,fraction);
                    var elapsed = (System.nanoTime() - start) / 1_000_000_000.0;
                    // A script processes combined tables in phases of unknown duration.
                    // Estimate time only from completed images of comparable work.
                    var eta=estimateRemaining(step.kind(),selected.size(),elapsed,fraction);
                    progress(id, "Running", fraction, detail, eta);
                };
                var sources=List.copyOf(selected.values());
                stats.beginAdapter();
                List<ProjectImageEntry<BufferedImage>> result;
                Files.createDirectory(folder);
                try{
                    comparisons.before(id,sources,folder,cancelled::get);
                    settings = comparisons.configure(id,settings);
                    result = incomingResults.isEmpty() ? invoke(step,sources,folder,settings,notify)
                            : invokeAnalysisWithResults(step,sources,incomingResults,folder,settings,notify);
                    comparisons.after(id,result,folder,cancelled::get);
                }catch(Exception|LinkageError failure){
                    if(temporary)for(var candidate:processingProject().getImageList()){
                        if(earlierImageIds.contains(candidate.getID()))continue;
                        try{
                            var uris=candidate.getURIs();
                            if(uris.size()==1 && Path.of(uris.iterator().next()).toRealPath().startsWith(folder.toRealPath()))
                                temporaryOutputs.put(candidate.getID(),candidate);
                        }catch(Exception ignored){ /* Never remove an entry of uncertain provenance. */ }
                    }
                    throw failure;
                }
                stats.endAdapter();
                if (temporary) {
                    for (var entry : result)
                        if (!earlierImageIds.contains(entry.getID())) temporaryOutputs.put(entry.getID(), entry);
                }
                if (WorkflowTiming.followsInputOrder(step.kind())) {
                    WorkflowTiming.copyToOutputs(step.kind(), List.copyOf(selected.values()), result, settings, folder);
                    processingProject().syncChanges();
                }
                if (step.kind() == Workflow.Kind.EXPORT)
                    WorkflowAcquisition.completeExport(folder, selected);
                if (step.kind().producesProjectImages() || step.kind() == Workflow.Kind.EXPORT) {
                    WorkflowStorage.compact(folder, plateSteps.contains(current), cancelled::get, detail -> progress(id,"Running",1,detail,-1));
                    check();
                }
                if (step.kind() == Workflow.Kind.SEGMENTATION || step.kind() == Workflow.Kind.PIXELS
                        || step.kind()==Workflow.Kind.SPOT_DETECTION || step.kind()==Workflow.Kind.SPOT_TRACKING
                        || step.kind() == Workflow.Kind.WATERSHED || step.kind()==Workflow.Kind.CHANNEL_THRESHOLD || step.kind() == Workflow.Kind.GROOVY || step.kind()==Workflow.Kind.MEASURE_FRAMES)
                    ImageGroups.updateObjects(processingGui(), processingProject(), result, cancelled::get);
                outputs.put(id, result);
                if(provenance!=null)provenance.route(step,sources,result);
                animation.capture(step,selected.values(),result);
                stats.record(step,result);
                var view=workflow.editor().boxes().get(id);
                if(temporary && result.size()==1 && view!=null && view.preview()){
                    try{
                        var jpeg=StepPreview.render(result.getFirst(),null,step,false,null);
                        if(jpeg!=null)Files.write(folder.resolve("preview.jpg"),jpeg);
                    }catch(Exception e){
                        org.slf4j.LoggerFactory.getLogger(WorkflowRun.class).debug("Could not save step thumbnail",e);
                    }
                }
                if (step.kind().analysisArchive())
                    registerResults(id, folder.resolve("analysis.zip"));
                if (step.kind() == Workflow.Kind.TRACKASTRA) synchronized (this) {
                    analysisResults.put(id, folder.resolve("analysis.zip"));
                }
                if (step.kind() == Workflow.Kind.HCS_PLATE_QUALITY) {
                    var path = folder.resolve("plate-quality.html");
                    if (Files.isRegularFile(path)) synchronized (this) { qualityResults.put(id, path); }
                }
                if (step.kind() == Workflow.Kind.CONFLUENCE) synchronized (this) {
                    var report = folder.resolve("confluence.html");
                    var archive = folder.resolve("confluence.zip");
                    if (Files.isRegularFile(report)) qualityResults.put(id, report);
                    if (Files.isRegularFile(archive)) analysisResults.put(id, archive);
                }
                Path picture=analysisResults.get(id);
                stats.files(folder,picture,step.kind());
                preview(step,result.isEmpty() ? selected.values() : result,picture);
                // Object-only adapters often have no files. Never remove populated output folders.
                if(step.kind()==Workflow.Kind.SEGMENTATION || step.kind()==Workflow.Kind.PIXELS)
                    try{Files.deleteIfExists(folder);}catch(java.io.IOException ignored){}
                var detail = switch (step.kind()) {
                    case ANALYSIS -> "Analysis archive saved";
                    case PLATE_ANALYSIS -> "Well and field summaries saved";
                    case TRACK_ANALYSIS -> "Track analysis saved";
                    case COMPARE_SEGMENTATIONS -> "Segmentation comparison saved";
                    case SPOT_DETECTION -> "Spots saved for " + result.size() + " image(s)";
                    case SPOT_TRACKING -> "Tracks saved for " + result.size() + " image(s)";
                    case MEASURE_FRAMES -> "Frame measurements saved";
                    case INTERACTIVE_ANALYSIS -> "PNG and SVG charts saved";
                    case HCS_PLATE_QUALITY -> "Plate quality report saved";
                    case CONFLUENCE -> "Confluence report saved";
                    case TRACKASTRA -> "Track measurements saved";
                    case CHANNEL_THRESHOLD -> "Threshold annotations saved for " + result.size() + " image(s)";
                    case WATERSHED -> "Watershed cells saved for " + result.size() + " image(s)";
                    case MEASURE_OBJECTS -> measurementSummary(folder);
                    case GROOVY -> "Script applied to " + result.size() + " image(s)";
                    case EXPORT -> result.size() + " images exported";
                    case IMAGE_CHECK -> result.size() + " / " + selected.size() + " images forwarded";
                    default -> result.size() + " images";
                };
                progress(id,"Done",1,detail,0);
            }
            check();
            synchronized (this) {
                if (states.values().stream().anyMatch(value -> value.state().equals("Deferred")))
                    summary += " Open Interactive Analysis settings to choose a chart.";
            }
            if(gui!=null)series.save(output);

        } catch (Exception | LinkageError error) {
            var cause = underlying(error);
            boolean stopped = cancelled.get() || cause instanceof CancellationException;
            var text = cause.getMessage() == null ? cause.toString() : cause.getMessage();
            if (!stopped && output != null) {
                try (var out = Files.newBufferedWriter(output.resolve("error.txt"));
                     var writer = new java.io.PrintWriter(out)) {
                    cause.printStackTrace(writer);
                } catch (java.io.IOException ignored) {}
            }
            outcome = stopped ? "Stopped" : "Failed";
            summary = stopAt(current, stopped, text);
        } finally {
            if(!temporaryOutputs.isEmpty()){
                try{
                    var cleanup=gui==null?removeTemporaryOutputs(temporaryOutputs):
                            WorkflowImageObjects.applyOnFx(()->removeTemporaryOutputs(temporaryOutputs));
                    synchronized(this){outputCleanup=cleanup;}
                    summary+=" "+cleanup.summary();
                }catch(Exception cleanupError){
                    if("Finished".equals(outcome))outcome="Failed";
                    summary+=" Temporary image cleanup incomplete · "+cleanupError.getMessage();
                }
            }
            stats.end();
            stats.save(output);
            animation.finish(states,"Finished".equals(outcome));
            for (var folder : exportFolders) {
                try {
                    var report = snapshot();
                    report.addProperty("state", outcome);
                    report.addProperty("message", summary);
                    report.remove("output");
                    report.addProperty("started", started.toString());
                    report.addProperty("finished", java.time.Instant.now().toString());
                    report.add("inputs", Workflow.JSON.toJsonTree(runInputs.values().stream().map(entry ->
                            Map.of("id", entry.getID(), "name", entry.getImageName(), "image_group", ImageGroups.name(entry))).toList()));
                    report.add("stepTypes", Workflow.JSON.toJsonTree(order.stream().collect(java.util.stream.Collectors.toMap(
                            Workflow.Step::id, step -> step.kind().label, (left, right) -> left, LinkedHashMap::new))));
                    Files.writeString(folder.resolve("workflow-run.json"), Workflow.JSON.toJson(report));
                } catch (java.io.IOException e) {
                    org.slf4j.LoggerFactory.getLogger(WorkflowRun.class).warn("Could not save workflow export summary", e);
                }
            }
            if ("Finished".equals(outcome) && !analysisOnly && trialPreview==null)
                measurements=ScriptMeasurements.completed(workflow,output,originalSelection);
            finish(outcome, summary);
        }
    }

    private static String measurementSummary(Path folder)throws java.io.IOException{
        var rows=JsonParser.parseString(Files.readString(folder.resolve("measurements.json"))).getAsJsonArray();
        long count=0;int empty=0;
        for(var item:rows){
            int n=item.getAsJsonObject().get("measuredObjects").getAsInt();count+=n;
            if(n==0)empty++;
        }
        return count+" objects measured"+(empty>0?" · No objects in "+empty+" of "+rows.size()+" images":"");
    }

    private OutputCleanup removeTemporaryOutputs(Map<String, ProjectImageEntry<BufferedImage>> outputs) throws Exception {
        // Cancellation must not prevent release of our temporary entries.
        if (gui != null && gui.getProject() != project)
            throw new CancellationException("The active project changed before output cleanup.");
        var remove = new LinkedHashMap<>(outputs);
        remove.values().retainAll(processingProject().getImageList());
        int retained = 0;
        if (processingGui() != null) {
            var viewers = List.copyOf(gui.getViewerManager().getAllViewers());
            for (var viewer : viewers) {
                var data = viewer.getImageData();
                var entry = data == null ? null : project.getEntry(data);
                if (entry != null && data.isChanged() && remove.remove(entry.getID()) != null) retained++;
            }
            for (var viewer : viewers) {
                var data = viewer.getImageData();
                var entry = data == null ? null : project.getEntry(data);
                if (entry != null && remove.containsKey(entry.getID())) viewer.setImageData(null);
            }
        }
        if (!remove.isEmpty()) {
            // Drop the project entries while retaining the run's image files and saved image data.
            processingProject().removeAllImages(remove.values(), false);
            processingProject().syncChanges();
            if (processingGui() != null) gui.refreshProject();
        }
        return new OutputCleanup(remove.size(), retained);
    }

    private Map<String, Path> incomingResultArchives(String stepId) {
        var sources = new LinkedHashMap<String, Path>();
        for (var link : workflow.links()) {
            if (!link.target().equals(stepId) || link.port() != Workflow.Port.RESULTS) continue;
            var archive = resultsArchive(link.source());
            if (archive == null) archive = earlierArchives.get(link.source());
            if (archive != null) sources.put(link.source(), archive);
        }
        return sources;
    }

    private void saveResults(Workflow.Step step, List<Path> summaryFolders) throws Exception {
        var id = step.id();
        var sources = incomingResultArchives(id);
        if (sources.isEmpty()) {
            progress(id, "Skipped", 1, "The connected analysis steps produced no results.", 0);
            return;
        }
        var folder = Files.createDirectory(output.resolve(id));
        summaryFolders.add(folder);
        progress(id, "Running", 0, "Saving results", -1);
        adapter(step.kind()).getMethod("save", Map.class, JsonObject.class, Path.class, String.class,
                BooleanSupplier.class, BiConsumer.class).invoke(null, sources, step.settings(), folder, workflowName,
                (BooleanSupplier) cancelled::get, (BiConsumer<Double, String>) (fraction, detail) ->
                        progress(id, "Running", fraction, detail, -1));
        stats.files(folder,null,step.kind());
        preview(step, List.of(), folder.resolve("results/results.json"));
        progress(id, "Done", 1, sources.size() == 1 ? "Saved 1 analysis result set"
                : "Saved " + sources.size() + " analysis result sets", 0);
    }

    private void publishOmero(Workflow.Step step, List<Path> summaryFolders) throws Exception {
        var id = step.id();
        var archives = incomingResultArchives(id);
        if (archives.isEmpty()) {
            progress(id, "Skipped", 1, "The connected CI Analysis steps produced no results.", 0);
            return;
        }
        var folder = Files.createDirectory(output.resolve(id));
        summaryFolders.add(folder);
        progress(id, "Running", 0, "Preparing OMERO results", -1);
        var message = (String) omeroPublishMethod(adapter(step.kind()))
                .invoke(null, archives, step.adapterSettings(), folder, workflowName,
                        (BooleanSupplier) cancelled::get, (BiConsumer<Double, String>) (fraction, detail) ->
                                progress(id, "Running", fraction, detail, -1));
        progress(id, "Done", 1, message, 0);
    }

    private static java.lang.reflect.Method omeroPublishMethod(Class<?> type) throws NoSuchMethodException {
        return type.getMethod("publish", Map.class, JsonObject.class, Path.class, String.class, BooleanSupplier.class, BiConsumer.class);
    }

    private static Throwable underlying(Throwable error) {
        while (error.getCause() != null && (error instanceof InvocationTargetException
                || error instanceof java.util.concurrent.ExecutionException || error instanceof JsonParseException
                || error.getClass() == RuntimeException.class
                   && java.util.Objects.toString(error.getMessage(), "").startsWith("Failed to invoke constructor "))) {
            error = error.getCause();
        }
        return error;
    }

    static long estimateRemaining(Workflow.Kind kind,int images,double elapsed,double fraction){
        if(kind.analysisArchive() || kind==Workflow.Kind.SAVE_RESULTS || images<2 || elapsed<2 ||
                !(fraction>0 && fraction<1) || !Double.isFinite(elapsed))return -1;
        double done=fraction*images;
        if(done<1 || Math.abs(done-Math.rint(done))>1e-6)return -1;
        long estimate=Math.round(elapsed*(1-fraction)/fraction);
        return estimate>0?estimate:-1;
    }

    private synchronized String stopAt(String current, boolean cancelled, String reason) {
        stoppedAt = current;
        if(!cancelled){
            var original=reason.strip();
            errorDetail=original.length()<=8000?original:original.substring(0,500)+"\n…\n"+original.substring(original.length()-7400);
        }
        var detail = reason.replaceAll("\\s+", " ").strip();
        if (detail.length() > 400) detail = detail.substring(0,120)+" … "+detail.substring(detail.length()-276);
        if (current != null) {
            var old = states.get(current);
            states.put(current, new Progress(cancelled ? "Stopped" : "Failed", old.fraction(), detail, -1));
        }
        states.replaceAll((id, step) -> step.state().equals("Waiting")
                ? new Progress("Not run", 0, "The workflow stopped before this step.", -1) : step);
        return current == null ? detail : workflow.step(current).kind().label + " (" + current + ") · " + detail;
    }

    private synchronized void progress(String id, String status, double fraction, String detail, long eta) {
        if(!"Running".equals(status))stats.end();
        var old = states.get(id);
        long now = System.nanoTime();
        boolean running="Running".equals(status);
        if(!Double.isFinite(fraction))fraction=old.fraction();
        states.put(id,new Progress(status,Math.min(running?.99:1,Math.max(old.fraction(),fraction)),
                Objects.toString(detail,""),eta));
        sampledAt.put(id,now);
        if(running)message=workflow.step(id).kind().label+" · "+Objects.toString(detail,"");
        // Do not lose a phase change just before a long operation with no callbacks.
        boolean phaseChanged = running && workflow.step(id).kind().analysisArchive()
                && !Objects.equals(old.message(), detail);
        if (!running || !"Running".equals(old.state()) || phaseChanged || now - lastUpdate >= 80_000_000L) {
            lastUpdate = now;
            notifyChanged();
        }
    }

    private synchronized void finish(String next, String detail) {
        message = detail;
        state = next;
        notifyChanged();
    }

    private void notifyChanged() {
        if (gui == null) changed.run();
        else if (updatePending.compareAndSet(false, true)) {
            Platform.runLater(() -> {
                updatePending.set(false);
                changed.run();
            });
        }
    }

    JsonObject executeHeadless() {
        if (gui != null) throw new IllegalStateException("Use the desktop runner for an interactive workflow.");
        if(HeadlessWorkflow.bilayers())provenance=new BilayersProvenance();
        execute();
        var result=snapshot();
        if(provenance!=null)provenance.append(result);
        return result;
    }

    private void registerResults(String step, Path archive) throws ReflectiveOperationException {
        var analysis = adapter(Workflow.Kind.ANALYSIS);
        if ((boolean) analysis.getMethod("resultsAvailable", Path.class).invoke(null, archive)) {
            synchronized (this) { analysisResults.put(step, archive); }
        }
    }

    synchronized Path resultsArchive(String step) { return analysisResults.get(step); }

    boolean canRerunAnalysis(Workflow editor) {
        if (running()) return false;
        if (measurements!=null && editor.steps().stream().anyMatch(s->measurements.eligible(editor,s))) return true;
        return "Finished".equals(state) && editor.steps().stream().anyMatch(step -> canReuseAnalysis(editor,step));
    }

    private synchronized boolean canReuseAnalysis(Workflow editor,Workflow.Step step) {
        if (!step.kind().analysisSettings() || !interactiveInputs.containsKey(step.id())
                || !upstream(workflow,step.id()).equals(upstream(editor,step.id()))
                || workflow.step(step.id()).kind()!=step.kind()) return false;
        if (step.kind()==Workflow.Kind.TRACK_ANALYSIS) {
            var results=editor.links().stream().filter(l -> l.target().equals(step.id()) && l.port()==Workflow.Port.RESULTS).toList();
            return !results.isEmpty() && results.stream().allMatch(l -> {
                var file=analysisResults.getOrDefault(l.source(),earlierArchives.get(l.source()));
                return file!=null && Files.isRegularFile(file);
            });
        }
        return !step.adapterSettings().isEmpty() && !interactiveInputs.get(step.id()).isEmpty();
    }

    synchronized List<ProjectImageEntry<BufferedImage>> interactiveInputs(Workflow editor, String stepId) {
        var entries = interactiveInputs.getOrDefault(stepId, List.of());
        if (entries.isEmpty()) return entries;
        return upstream(workflow,stepId).equals(upstream(editor,stepId)) ? entries : List.of();
    }

    synchronized Path qualityReport(String step) { return qualityResults.get(step); }

    static void showQualityResults(QuPathGUI gui, javafx.stage.Window owner, Path report) throws ReflectiveOperationException {
        adapter(Workflow.Kind.HCS_PLATE_QUALITY)
                .getMethod("showResults", QuPathGUI.class, javafx.stage.Window.class, Path.class)
                .invoke(null, gui, owner, report);
    }

    static void showConfluenceResults(QuPathGUI gui, javafx.stage.Window owner, Path report) throws ReflectiveOperationException {
        adapter(Workflow.Kind.CONFLUENCE).getMethod("showResults", QuPathGUI.class, javafx.stage.Window.class, Path.class)
                .invoke(null, gui, owner, report);
    }

    @SuppressWarnings("unchecked")
    private List<ProjectImageEntry<BufferedImage>> invokeAnalysisWithResults(Workflow.Step step,
            List<ProjectImageEntry<BufferedImage>> entries, Map<String, Path> archives, Path folder, JsonObject settings,
            BiConsumer<Double, String> progress) throws Exception {
        return (List<ProjectImageEntry<BufferedImage>>) adapter(step.kind()).getMethod("runWithResults",
                QuPathGUI.class, Project.class, List.class, Map.class, JsonObject.class, Path.class, BooleanSupplier.class, BiConsumer.class)
                .invoke(null, processingGui(), processingProject(), entries, archives, settings, folder, (BooleanSupplier) cancelled::get, progress);
    }

    static void showResults(QuPathGUI gui, javafx.stage.Window owner, Path archive) throws ReflectiveOperationException {
        showResults(gui,owner,archive,Workflow.Kind.ANALYSIS);
    }
    static void showResults(QuPathGUI gui, javafx.stage.Window owner, Path archive, Workflow.Kind kind) throws ReflectiveOperationException {
        var viewer = switch (kind) {
            case PLATE_ANALYSIS, TRACK_ANALYSIS -> adapter(kind);
            case ANALYSIS, INTERACTIVE_ANALYSIS, TRACKASTRA, COMPARE_SEGMENTATIONS -> adapter(Workflow.Kind.ANALYSIS);
            default -> throw new IllegalArgumentException("No analysis archive viewer for " + kind.label);
        };
        if (kind == Workflow.Kind.INTERACTIVE_ANALYSIS || kind == Workflow.Kind.TRACKASTRA
                || kind == Workflow.Kind.COMPARE_SEGMENTATIONS) {
            try {
                viewer.getMethod("showResults", QuPathGUI.class, javafx.stage.Window.class, Path.class, String.class)
                        .invoke(null, gui, owner, archive, kind.label);
                return;
            } catch (NoSuchMethodException previousVersion) {
                // Older CI Analysis builds expose only the three-argument viewer.
            }
        }
        viewer.getMethod("showResults", QuPathGUI.class, javafx.stage.Window.class, Path.class)
                .invoke(null, gui, owner, archive);
    }

    static Class<?> adapter(Workflow.Kind kind) {
        try {
            return Class.forName(kind.adapter, true, WorkflowRun.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError error) {
            throw new IllegalStateException(missingExtension(kind), error);
        }
    }

    static boolean available(Workflow.Kind kind, QuPathGUI gui) {
        if (kind.adapter == null) return true;
        var extension = kind.extensionMenu();
        if (gui != null && extension != null && gui.getMenu("Extensions>" + extension, false) == null
                && (kind != Workflow.Kind.HCS_PLATE || gui.getMenu("Extensions>CI HCS OME-Zarr", false) == null))
            return false;
        try {
            var type = Class.forName(kind.adapter, false, WorkflowRun.class.getClassLoader());
            if (kind == Workflow.Kind.OMERO_RESULTS) {
                omeroPublishMethod(type);
                return Boolean.TRUE.equals(type.getMethod("available").invoke(null));
            }
            return true;
        } catch (ReflectiveOperationException | LinkageError error) {
            return false;
        }
    }

    static String missingExtension(Workflow.Kind kind) {
        var extension = kind.extensionMenu() == null ? kind.label : kind.extensionMenu();
        return "Missing extension: " + extension + ". Install a version with " + kind.label + " workflow support.";
    }

    static String settingsProblem(Workflow.Step step) {
        if (step.bypass() || step.kind().adapter == null) return null;
        if (step.needsSettings()) return "Configure " + step.kind().label + " before running.";
        try {
            var type = adapter(step.kind());
            if (step.importsHcsCells()) {
                try { hcsSourceMethod(type); }
                catch (NoSuchMethodException error) { return "Install CI HCS 0.1.2 or newer for cell import."; }
            }
            var check = type.getMethod("validateRunSettings", JsonObject.class);
            check.invoke(null, step.adapterSettings());
            return null;
        } catch (NoSuchMethodException ignored) {
            if (step.kind() == Workflow.Kind.PIXELS && step.settings().has("measurementMode")
                    && !new JsonPrimitive("CLASSIFIER").equals(step.settings().get("measurementMode")))
                return "Install CI Pixel Classifier 0.3.6 or later for full-resolution measurements.";
            return null;
        } catch (ReflectiveOperationException | IllegalStateException error) {
            var cause = underlying(error);
            return cause.getMessage() == null ? cause.toString() : cause.getMessage();
        }
    }

    @SuppressWarnings("unchecked")
    static ImageData<BufferedImage> hcsExample(Workflow.Step step) throws Exception {
        return (ImageData<BufferedImage>) adapter(Workflow.Kind.HCS_PLATE)
                .getMethod("openExample", JsonObject.class).invoke(null, step.adapterSettings());
    }

    static JsonObject configure(QuPathGUI gui, javafx.stage.Window owner, Workflow.Step step, ImageData<BufferedImage> data) throws Exception {
        var settings = step.adapterSettings().deepCopy();
        if (step.kind() == Workflow.Kind.ANALYSIS && settings.has("script") && !settings.has("scriptName"))
            settings.addProperty("scriptName", step.id() + ".py");
        if (step.kind() == Workflow.Kind.GROOVY && !settings.has("scriptName"))
            settings.addProperty("scriptName", step.id() + ".groovy");
        return (JsonObject)adapter(step.kind()).getMethod("configure", QuPathGUI.class, javafx.stage.Window.class, ImageData.class, JsonObject.class)
                .invoke(null, gui, owner, data, settings);
    }

    static JsonObject configureInteractive(QuPathGUI gui, javafx.stage.Window owner, Workflow.Step step,
            ImageData<BufferedImage> sample, List<ProjectImageEntry<BufferedImage>> entries, Path archive) throws Exception {
        var type = adapter(step.kind());
        var settings = step.adapterSettings().deepCopy();
        try {
            return (JsonObject)type.getMethod("configureWithResults", QuPathGUI.class, javafx.stage.Window.class,
                            ImageData.class, List.class, JsonObject.class, Path.class)
                    .invoke(null, gui, owner, sample, entries, settings, archive);
        } catch (NoSuchMethodException error) {
            if (entries.isEmpty()) return configure(gui, owner, step, sample);
            return (JsonObject)type.getMethod("configureFromRun", QuPathGUI.class, javafx.stage.Window.class,
                            List.class, JsonObject.class)
                    .invoke(null, gui, owner, entries, settings);
        }
    }

    private static java.lang.reflect.Method hcsSourceMethod(Class<?> type) throws NoSuchMethodException {
        return type.getMethod("runSource", QuPathGUI.class, Project.class, JsonObject.class, Path.class,
                String.class, BooleanSupplier.class, BiConsumer.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<ProjectImageEntry<BufferedImage>>> invokeHcsSource(
            Workflow.Step step, Path folder, BiConsumer<Double, String> report) throws Exception {
        return (Map<String, List<ProjectImageEntry<BufferedImage>>>) hcsSourceMethod(adapter(step.kind()))
                .invoke(null, processingGui(), processingProject(), step.adapterSettings(), folder, step.id(),
                        (BooleanSupplier) cancelled::get, report);
    }

    private List<ProjectImageEntry<BufferedImage>> invoke(Workflow.Step step,
            List<ProjectImageEntry<BufferedImage>> entries, Path folder, BiConsumer<Double, String> progress) throws Exception {
        return invoke(step, entries, folder, step.adapterSettings(), progress);
    }

    @SuppressWarnings("unchecked")
    private List<ProjectImageEntry<BufferedImage>> invoke(Workflow.Step step,
            List<ProjectImageEntry<BufferedImage>> entries, Path folder, JsonObject settings,
            BiConsumer<Double, String> progress) throws Exception {
        return List.copyOf((List<ProjectImageEntry<BufferedImage>>)adapter(step.kind()).getMethod("run", QuPathGUI.class,
                Project.class, List.class, JsonObject.class, Path.class, BooleanSupplier.class, BiConsumer.class)
                .invoke(null, processingGui(), processingProject(), entries, settings, folder, (BooleanSupplier)cancelled::get, progress));
    }
}
