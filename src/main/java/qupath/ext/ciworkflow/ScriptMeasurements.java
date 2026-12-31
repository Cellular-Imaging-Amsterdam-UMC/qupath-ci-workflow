package qupath.ext.ciworkflow;

import com.google.gson.JsonParser;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** One full run supplies every script input. Never mix snapshots from different runs. */
record ScriptMeasurements(Workflow workflow, Path folder, List<String> selection,
                          Map<String,Path> archives, Set<String> scripts) {
    private static final String INDEX = "measurement-inputs.json";

    static ScriptMeasurements completed(Workflow graph, Path dir, List<String> inputs) {
        if (dir == null || !graph.has(Workflow.Kind.ANALYSIS)) return null;
        try {
            Files.writeString(dir.resolve(INDEX), Workflow.JSON.toJson(inputs), StandardOpenOption.CREATE_NEW);
            return inspect(graph,dir,inputs);
        } catch (IOException | RuntimeException | LinkageError ex) {
            warn(ex);
            return null;
        }
    }

    // Only performed on the archive worker. Earlier versions wrote the selection in the export summary.
    static ScriptMeasurements latest(Path project, String filename) {
        try {
            for (var dir : WorkflowRunDirectory.history(project,filename)) {
                if (Files.exists(dir.resolve("analysis-only.txt"))) continue;
                if (Files.exists(dir.resolve("error.txt"))) return null;
                var graph=Workflow.read(dir.resolve("workflow.json"));
                if (!graph.has(Workflow.Kind.ANALYSIS)) return null;
                var index=dir.resolve(INDEX);
                if (Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS)) {
                    var inputs=List.of(Workflow.JSON.fromJson(Files.readString(index),String[].class));
                    return inspect(graph,dir,inputs);
                }
                for (var step:graph.steps()) {
                    if (step.kind()!=Workflow.Kind.SAVE_RESULTS && step.kind()!=Workflow.Kind.EXPORT) continue;
                    var file=dir.resolve(step.id()).resolve("workflow-run.json");
                    if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(dir)) continue;
                    var report=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                    if (!"Finished".equals(report.get("state").getAsString())) return null;
                    var inputs=new ArrayList<String>();
                    for (var item:report.getAsJsonArray("inputs")) {
                        var e=item.getAsJsonObject();
                        inputs.add(e.get("id").getAsString()+"|"+e.get("name").getAsString()+"|"+e.get("image_group").getAsString());
                    }
                    return inspect(graph,dir,inputs);
                }
                return null;
            }
        } catch (IOException | RuntimeException | LinkageError ex) {
            warn(ex);
        }
        return null;
    }

    private static void warn(Throwable ex) {
        org.slf4j.LoggerFactory.getLogger(ScriptMeasurements.class).warn("Cannot reuse the last workflow measurements",ex);
    }

    private static ScriptMeasurements inspect(Workflow graph, Path dir, List<String> inputs) {
        var archives = new LinkedHashMap<String,Path>();
        var scripts = new HashSet<String>();
        try {
            var check=WorkflowRun.adapter(Workflow.Kind.ANALYSIS).getMethod("canReplay",Path.class,boolean.class);
            for (var step:graph.steps()) {
                var file=WorkflowRunDirectory.archive(dir,step.id());
                if (file!=null) archives.put(step.id(),file);
                if (step.kind()==Workflow.Kind.CONFLUENCE) {
                    var report=dir.resolve(step.id()).resolve("confluence.zip");
                    if (Files.isRegularFile(report,LinkOption.NOFOLLOW_LINKS) && report.toRealPath().startsWith(dir))
                        archives.put(step.id(),report);
                }
            }
            for (var step:graph.steps()) {
                var file=archives.get(step.id());
                if (step.kind()!=Workflow.Kind.ANALYSIS || file==null) continue;
                var links=graph.links().stream().filter(l -> l.target().equals(step.id()) && l.port()==Workflow.Port.RESULTS).toList();
                if (links.stream().allMatch(l -> archives.containsKey(l.source())) &&
                        (boolean)check.invoke(null,file,!links.isEmpty())) scripts.add(step.id());
            }
        } catch (NoSuchMethodException unavailable) {
            return null; // An earlier CI Analysis has no measurement replay API.
        } catch (IOException | ReflectiveOperationException ex) {
            warn(ex);
            return null;
        }
        return scripts.isEmpty()?null:new ScriptMeasurements(graph,dir,List.copyOf(inputs),Map.copyOf(archives),Set.copyOf(scripts));
    }

    boolean matches(Workflow graph,List<ProjectImageEntry<BufferedImage>> current) {
        return (!graph.has(Workflow.Kind.INPUT) || selection.equals(WorkflowRun.selection(current)))
                && graph.steps().stream().anyMatch(s->eligible(graph,s));
    }

    boolean eligible(Workflow graph,Workflow.Step step) {
        if (step.kind()!=Workflow.Kind.ANALYSIS || !scripts.contains(step.id()) || step.bypass()) return false;
        var settings=step.adapterSettings();
        if (!settings.has("script") || settings.get("script").getAsString().isBlank()) return false;
        var old=workflow.step(step.id()).adapterSettings();
        for (String key : List.of("annotations","detections"))
            if (!Objects.equals(old.get(key),settings.get(key))) return false;
        // Script edits on an earlier CI Analysis step are allowed if that step will also run.
        // Changes to the actual data path or measurement choices always require a full run.
        var ids=graph.upstreamIds(step.id());
        if (!ids.equals(workflow.upstreamIds(step.id()))) return false;
        if (!graph.links().stream().filter(l -> ids.contains(l.target())).toList().equals(
                workflow.links().stream().filter(l -> ids.contains(l.target())).toList())) return false;
        for (var id:ids) {
            if (id.equals(step.id())) continue;
            var before=workflow.step(id);
            var now=graph.step(id);
            if (before.kind()!=now.kind() || before.bypass()!=now.bypass()) return false;
            if (before.adapterSettings().equals(now.adapterSettings())) continue;
            if (now.kind()!=Workflow.Kind.ANALYSIS || !scripts.contains(id)) return false;
            for (String key : List.of("annotations","detections"))
                if (!Objects.equals(before.adapterSettings().get(key),now.adapterSettings().get(key))) return false;
        }
        return true;
    }

    boolean forName(String name) {
        return folder.getParent().getParent().getFileName().toString().equals(WorkflowRunDirectory.name(name));
    }

    String scope() {
        return folder.getFileName()+"\n"+String.join("\n",selection.stream().limit(5).toList());
    }
}
