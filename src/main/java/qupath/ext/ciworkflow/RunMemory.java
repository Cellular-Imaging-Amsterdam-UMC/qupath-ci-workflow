package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.projects.Project;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;

/** One editor session only. Never deserialize results or trust a path from a graph as a cached result. */
final class RunMemory {
    private record Entry(String key, List<ProjectImageEntry<BufferedImage>> inputs,
                         List<ProjectImageEntry<BufferedImage>> outputs, String stamp, Map<String,String> mutations) {}
    private final Map<String,Entry> cache=new HashMap<>();
    // A project entry owns one hierarchy. Parallel segmentation branches update that
    // same file, so an individual file stamp taken after just one branch goes stale.
    private record ObjectBatch(Project<BufferedImage> project, String name,
                               List<ProjectImageEntry<BufferedImage>> images,
                               Map<String,String> writes, String stamp) {}
    private ObjectBatch batch;
    synchronized void clear(){cache.clear();batch=null;}

    static boolean eligible(Workflow.Step step) {
        return !step.bypass() && (step.kind().producesProjectImages() && step.keepOutputInProject()
                || switch(step.kind()) {
                    case SEGMENTATION, MEASURE_OBJECTS, EXTRA_MEASUREMENTS -> true;
                    default -> false;
                });
    }

    static String key(Workflow graph, Workflow.Step step) {
        var sub=graph.through(step.id());
        return Workflow.JSON.toJson(List.of(sub.links(),sub.steps().stream().map(s->
                List.of(s.id(),s.kind(),s.settings(),s.bypass())).toList()));
    }

    private static String stamp(List<ProjectImageEntry<BufferedImage>> input,
                                List<ProjectImageEntry<BufferedImage>> output) throws Exception {
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        var entries=new LinkedHashSet<>(input);
        entries.addAll(output);
        for (var entry:entries) {
            add(digest,entry.getID(),entry.getImageName(),new TreeMap<>(entry.getMetadata()));
            var uris=entry.getURIs();
            if(uris.isEmpty()) return null;
            for(var uri:uris){
                if(!"file".equalsIgnoreCase(uri.getScheme())) return null;
                var file=Path.of(uri);
                if(!Files.exists(file)) return null;
                if(Files.isDirectory(file) && !file.getFileName().toString().endsWith(".zarr")) return null;
                try(var paths=Files.walk(file)){
                    for(var path:paths.sorted().toList()) {
                        if(Files.isSymbolicLink(path)) return null;
                        add(digest,path,Files.size(path),Files.getLastModifiedTime(path));
                    }
                }
            }
            if(entry.hasImageData()){
                var data=entry.getEntryPath().resolve("data.qpdata");
                add(digest,data,Files.size(data),Files.getLastModifiedTime(data));
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
    private static String identity(Workflow graph,Workflow.Step step) throws Exception {
        var key=key(graph,step);
        if(step.kind()!=Workflow.Kind.SEGMENTATION)return key;
        var model=step.settings().get("model");
        if(model==null || !model.isJsonPrimitive())return key;
        var path=Path.of(model.getAsString());
        if(!path.isAbsolute())return key;
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        try(var files=Files.walk(path)){
            for(var p:files.sorted().toList()){
                if(Files.isSymbolicLink(p))throw new java.io.IOException("Linked model");
                add(digest,p,Files.size(p),Files.getLastModifiedTime(p));
            }
        }
        return key+HexFormat.of().formatHex(digest.digest());
    }

    private static boolean objectGraph(Workflow graph){
        // Reuse a shared hierarchy only when every writer and its inputs are known.
        boolean writes=false;
        for(var step:graph.steps()){
            if(step.bypass())return false;
            switch(step.kind()){
                case INPUT, INTERACTIVE_ANALYSIS, SAVE_RESULTS -> {}
                case SEGMENTATION -> {
                    if(graph.links().stream().anyMatch(l->l.target().equals(step.id())
                            && graph.step(l.source()).kind()!=Workflow.Kind.INPUT))return false;
                    writes=true;
                }
                case MEASURE_OBJECTS, EXTRA_MEASUREMENTS -> writes=true;
                default -> {return false;}
            }
        }
        return writes && graph.has(Workflow.Kind.INPUT);
    }

    private static void add(java.security.MessageDigest digest,Object... parts) {
        for(var part:parts) {
            digest.update(part.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte)0);
        }
    }

    final class Pass {
        private final Workflow graph;
        private final Project<BufferedImage> project;
        private final Map<String,Entry> previous;
        private final Map<String,Entry> fresh=new LinkedHashMap<>();
        private final Set<String> valid=new HashSet<>();
        private final Workflow editor;
        private final String name;
        private final ObjectBatch prior;
        private final Map<String,String> writes=new LinkedHashMap<>();
        private boolean shared;
        private List<ProjectImageEntry<BufferedImage>> images;
        private String lastStamp;

        Pass(Workflow graph, Project<BufferedImage> project,Workflow editor,String name){
            this.graph=graph;
            this.project=project;
            this.editor=editor;
            this.name=name;
            shared=objectGraph(graph);
            synchronized(RunMemory.this){
                previous=shared?Map.of():Map.copyOf(cache);
                prior=batch;
                clear();
            }
        }

        boolean resume(List<ProjectImageEntry<BufferedImage>> input) {
            images=input;
            if(!shared || prior==null || prior.project()!=project || !name.equals(prior.name())
                    || !input.equals(prior.images()) || !project.getImageList().containsAll(input))return false;
            try{
                boolean measured=false;
                for(var item:prior.writes().entrySet()){
                    var step=editor.step(item.getKey());
                    if(!item.getValue().equals(identity(editor,step)))return false;
                    if(step.kind()!=Workflow.Kind.SEGMENTATION)measured=true;
                }
                // A new segmentation after a measurement changes its population.
                if(measured && graph.steps().stream().anyMatch(s->s.kind()==Workflow.Kind.SEGMENTATION
                        && !prior.writes().containsKey(s.id())))return false;
                if(!prior.stamp().equals(stamp(input,List.of())))return false;
                writes.putAll(prior.writes());
                lastStamp=prior.stamp();
                return true;
            }catch(Exception ex){return false;}
        }

        List<Workflow.Step> retained(){
            return editor.steps().stream().filter(s->writes.containsKey(s.id()) &&
                    graph.steps().stream().noneMatch(n->n.id().equals(s.id()))).toList();
        }

        void source(String id){valid.add(id);}
        List<ProjectImageEntry<BufferedImage>> get(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> input) {
            var id=step.id();
            if(shared)return writes.containsKey(id) && images.equals(input)?input:null;
            var hit=previous.get(id);
            if(hit==null || !eligible(step) || !hit.inputs.equals(input)
                    || graph.links().stream().anyMatch(l->l.target().equals(id)&&!valid.contains(l.source()))
                    || !project.getImageList().containsAll(hit.outputs)) return null;
            try {
                if(!hit.key.equals(identity(graph,step)) || !hit.stamp.equals(stamp(input,hit.outputs))) return null;
                // A later step may have saved objects onto this exact output entry.
                // Reuse it only if the whole chain of those writes is still requested.
                for(var mutation:hit.mutations.entrySet()){
                    var later=graph.step(mutation.getKey());
                    if(!mutation.getValue().equals(identity(graph,later)))return null;
                }
            } catch(Exception e){return null;}
            valid.add(id);
            fresh.put(id,hit);

            return hit.outputs;
        }
        void store(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> input,
                   List<ProjectImageEntry<BufferedImage>> output) {
            if(!eligible(step)||output.isEmpty())return;
            try {
                if(shared){
                    if(!input.equals(images) || !output.equals(images)){shared=false;return;}
                    lastStamp=stamp(images,List.of());
                    writes.put(step.id(),identity(graph,step));
                    return;
                }
                var stamp=stamp(input,output);
                if(stamp==null)return;
                String identity=identity(graph,step);
                if(!step.kind().producesProjectImages() && graph.links().stream().filter(l->l.target().equals(step.id())).map(Workflow.Link::source).distinct().count()==1){
                    // Only absorb writes along a single linear path. Forks are recomputed conservatively.
                    for(var pair:fresh.entrySet()){
                        var old=pair.getValue();
                        if(!old.outputs.equals(input) || !output.equals(input))continue;
                        var last=old.mutations.isEmpty()?pair.getKey():new ArrayList<>(old.mutations.keySet()).getLast();
                        var writers=graph.links().stream().filter(l->l.source().equals(last)).map(Workflow.Link::target)
                                .filter(id->switch(graph.step(id).kind()){
                                    case INTERACTIVE_ANALYSIS, EXPORT, ANALYSIS -> false;
                                    default -> true;
                                }).distinct().toList();
                        if(!writers.equals(List.of(step.id())))continue;
                        var updates=new LinkedHashMap<>(old.mutations);
                        updates.put(step.id(),identity);
                        var now=stamp(old.inputs,old.outputs);
                        if(now!=null)pair.setValue(new Entry(old.key,old.inputs,old.outputs,now,updates));
                    }
                }
                fresh.put(step.id(),new Entry(identity,List.copyOf(input),List.copyOf(output),stamp,Map.of()));
            } catch(Exception ignored) { shared=false; /* Remote or unavailable entries are recomputed. */ }
        }
        void publish(){
            synchronized(RunMemory.this){
                cache.putAll(fresh);
                if(shared && lastStamp!=null && !writes.isEmpty())
                    batch=new ObjectBatch(project,name,images,Map.copyOf(writes),lastStamp);
            }
        }
    }
}
