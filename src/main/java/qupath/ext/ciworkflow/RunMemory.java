package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.projects.Project;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import qupath.lib.gui.prefs.PathPrefs;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Cache only project entry references and fingerprints. Resolve IDs against the open project. */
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
                    case SEGMENTATION, PIXELS, MEASURE_OBJECTS, EXTRA_MEASUREMENTS -> true;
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
        var visited=new HashSet<Path>();
        for (var entry:entries) {
            add(digest,entry.getID(),entry.getImageName(),new TreeMap<>(entry.getMetadata()));
            var uris=entry.getURIs();
            if(uris.isEmpty()) return null;
            for(var uri:uris){
                if(!"file".equalsIgnoreCase(uri.getScheme())) return null;
                var file=Path.of(uri);
                add(digest,file);
                if(!visited.add(file))continue;
                if(!Files.exists(file)) return null;
                if(file.getFileName().toString().equalsIgnoreCase("experiment.db")){
                    try(var files=Files.newDirectoryStream(file.getParent(),"images-*.db")){
                        for(var data:java.util.stream.StreamSupport.stream(files.spliterator(),false).sorted().toList()){
                            if(Files.isSymbolicLink(data))return null;
                            add(digest,data,Files.size(data),Files.getLastModifiedTime(data));
                        }
                    }
                }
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
    private static String identity(Project<BufferedImage> project,Workflow graph,Workflow.Step step) throws Exception {
        var key=hash(key(graph,step));
        if(step.kind()==Workflow.Kind.PIXELS){
            if(step.settings().has("region") && "CURRENT_SELECTION".equals(step.settings().get("region").getAsString()))
                throw new java.io.IOException("Viewer selection is not a stable input.");
            var model=project.getPixelClassifiers().get(step.settings().get("classifier").getAsString());
            if(model==null)throw new java.io.IOException("Missing pixel classifier.");
            return key+hash(qupath.lib.io.GsonTools.getInstance().toJson(model,qupath.lib.classifiers.pixel.PixelClassifier.class));
        }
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
                case INPUT, HCS_PLATE_QUALITY, INTERACTIVE_ANALYSIS, PLATE_ANALYSIS, TRACK_ANALYSIS, SAVE_RESULTS, EXPORT -> {}
                case ANALYSIS -> {
                    if(step.settings().has("scriptName") && step.settings().get("scriptName").getAsString().toLowerCase(Locale.ROOT).endsWith(".groovy"))return false;
                }
                case HCS_PLATE -> {if(step.importsHcsCells())return false;}
                case PIXELS -> {
                    // A pixel classifier can replace existing objects. Never merge its output with a sibling writer.
                    if(graph.steps().stream().anyMatch(other->other!=step && (other.kind()==Workflow.Kind.SEGMENTATION
                            || other.kind()==Workflow.Kind.PIXELS)))return false;
                    writes=true;
                }
                case SEGMENTATION -> {
                    if(graph.links().stream().anyMatch(l->l.target().equals(step.id())
                            && !graph.step(l.source()).kind().isSource()))return false;
                    writes=true;
                }
                case MEASURE_OBJECTS, EXTRA_MEASUREMENTS -> writes=true;
                default -> {return false;}
            }
        }
        return writes && (graph.has(Workflow.Kind.INPUT) || graph.has(Workflow.Kind.HCS_PLATE));
    }

    static void add(java.security.MessageDigest digest,Object... parts) {
        for(var part:parts) {
            digest.update(part.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte)0);
        }
    }

    private record Reference(String key,List<String> inputs,List<String> outputs,String stamp,Map<String,String> mutations){}
    private record Index(int version,String runtime,List<String> images,Map<String,String> writes,String stamp,Map<String,Reference> entries,Map<String,RunImages> temporary){}
    private static final String INDEX="reuse-v1.json";
    private static String hash(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static String preference(Path path,String name){
        return "ciWorkflow.cache."+hash(path.toAbsolutePath().normalize()+"|"+WorkflowRunDirectory.name(name)).substring(0,40);
    }
    static boolean enabled(Path path,String name){
        return PathPrefs.getUserPreferences().getBoolean(preference(path,name)+".on",false);
    }
    static void enable(Path path,String name,boolean value){
        PathPrefs.getUserPreferences().putBoolean(preference(path,name)+".on",value);
    }
    private static String runtime(Workflow editor)throws Exception{
        var versions=new TreeSet<String>();
        var types=new LinkedHashSet<Class<?>>();
        types.add(Workflow.class);
        types.add(Project.class);
        for(var step:editor.steps())if(eligible(step) || step.kind().producesProjectImages() || step.kind()==Workflow.Kind.HCS_PLATE)
            types.add(WorkflowRun.adapter(step.kind()));
        for(var type:types){
            var file=Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
            versions.add(file.getFileName()+"|"+Files.size(file)+"|"+Files.getLastModifiedTime(file));
        }
        return hash(versions.toString());
    }
    private static List<String> ids(List<ProjectImageEntry<BufferedImage>> entries){
        return entries.stream().map(ProjectImageEntry::getID).toList();
    }

    final class Pass {
        private final Workflow graph;
        private final Project<BufferedImage> project;
        private Project<BufferedImage> fieldProject;
        void fields(Project<BufferedImage> entries){fieldProject=entries;}
        private Project<BufferedImage> entries(){return fieldProject==null?project:fieldProject;}
        private final Map<String,Entry> previous;
        private final Map<String,Entry> fresh=new LinkedHashMap<>();
        private final Set<String> valid=new HashSet<>();
        private final Workflow editor;
        private final String name;
        private ObjectBatch prior;
        private final Map<String,String> writes=new LinkedHashMap<>();
        private boolean shared;
        private List<ProjectImageEntry<BufferedImage>> images;
        private String lastStamp;
        private Path lastFolder;
        private final Map<String,RunImages> restoredImages=new HashMap<>(),savedImages=new HashMap<>();
        private final Map<String,String> temporaryKeys=new HashMap<>();
        String reason="No verified previous run";

        private String imageKey(Workflow.Step step)throws Exception{
            var value=new StringBuilder(key(graph,step));
            for(var id:graph.upstreamIds(step.id())){
                var config=graph.step(id).settings();
                for(var field:List.of("weights","model","python")){
                    if(!config.has(field)||!config.get(field).isJsonPrimitive())continue;
                    var path=Path.of(config.get(field).getAsString());
                    if(path.isAbsolute()){
                        try(var files=Files.walk(path)){
                            for(var p:files.sorted().toList())value.append(p).append(Files.size(p)).append(Files.getLastModifiedTime(p));
                        }
                    }
                }
            }
            return hash(value.toString());
        }
        private String inputs(List<ProjectImageEntry<BufferedImage>> input)throws Exception{
            if(input.stream().allMatch(e->temporaryKeys.containsKey(e.getID())))
                return hash(input.stream().map(e->temporaryKeys.get(e.getID())).toList().toString());
            return stamp(input,List.of());
        }
        private boolean safe(Workflow.Step step){
            return graph.upstreamIds(step.id()).stream().map(graph::step).allMatch(s->!s.bypass() &&
                    (s.kind().isSource()&&!s.importsHcsCells() || s.kind().producesProjectImages() || s.kind()==Workflow.Kind.IMAGE_CHECK));
        }
        List<ProjectImageEntry<BufferedImage>> restoreImage(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> in,
                Path folder,qupath.lib.gui.QuPathGUI gui,java.util.function.BooleanSupplier stop)throws Exception{
            var item=restoredImages.get(step.id());
            if(item==null)return null;
            if(!safe(step)){reason="Upstream edits require a fresh image";return null;}
            try{
                if(!item.key().equals(imageKey(step)) || !item.inputs().equals(inputs(in))){
                    reason="Input, model or settings changed";return null;
                }
                var result=item.restore(gui,entries(),lastFolder.resolve(step.id()),folder,stop);
                reason=result==null?"Previous pixels changed":"Verified pixels copied from "+lastFolder.getFileName();
                return result;
            }catch(java.util.concurrent.CancellationException e){throw e;}
            catch(Exception unavailable){
                if(Files.exists(folder))throw unavailable;
                reason="Cached pixels unavailable";return null;
            }
        }
        void rememberImage(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> in,List<ProjectImageEntry<BufferedImage>> out,
                           Path folder,java.util.function.BooleanSupplier stop){
            if(out.isEmpty() || !safe(step))return;
            try{
                String signature=inputs(in);
                if(signature==null)return;
                var record=RunImages.capture(imageKey(step),signature,folder,out,stop);
                if(record==null)return;
                savedImages.put(step.id(),record);
                for(int i=0;i<out.size();i++)temporaryKeys.put(out.get(i).getID(),
                        hash(record.key()+signature+record.items().get(i).stamp()+i));
            }catch(java.util.concurrent.CancellationException e){throw e;}
            catch(Exception ex){org.slf4j.LoggerFactory.getLogger(RunMemory.class).debug("Cannot index temporary output",ex);}
        }

        Pass(Workflow graph, Project<BufferedImage> project,Workflow editor,String name){
            this.graph=graph;
            this.project=project;
            this.editor=editor;
            this.name=name;
            shared=objectGraph(graph);
            synchronized(RunMemory.this){
                previous=shared?new HashMap<>():new HashMap<>(cache);
                prior=batch;
                clear();
            }
        }

        // The small per-user anchor authenticates the local run index. Neither the workflow
        // nor the index supplies filesystem paths for loading outputs or running scripts.
        void begin(boolean reuse){
            prior=null;
            previous.clear();
            try{
                var prefs=PathPrefs.getUserPreferences();
                var key=preference(project.getPath(),name);
                var value=prefs.get(key,"");
                prefs.remove(key);
                prefs.flush();
                if(!reuse || value.isBlank())return;
                var parts=value.split("/",2);
                if(parts.length!=2)return;
                var run=WorkflowRunDirectory.history(project.getPath(),name).stream()
                        .filter(r->r.getFileName().toString().equals(parts[0])).findFirst().orElse(null);
                if(run==null)return;
                var path=run.resolve(INDEX);
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.size(path)>8*1024*1024)return;
                var json=Files.readString(path);
                if(!hash(json).equals(parts[1]))return;
                var index=Workflow.JSON.fromJson(json,Index.class);
                if(index.version()!=1 || !runtime(editor).equals(index.runtime()))return;
                lastFolder=run;
                if(index.temporary()!=null)restoredImages.putAll(index.temporary());
                reason="No reusable output for this step";
                var catalog=new HashMap<String,ProjectImageEntry<BufferedImage>>();
                for(var entry:entries().getImageList())catalog.put(entry.getID(),entry);
                if(shared && index.stamp()!=null){
                    var matched=index.images().stream().map(catalog::get).toList();
                    if(matched.contains(null))return;
                    prior=new ObjectBatch(project,name,matched,index.writes(),index.stamp());
                }else if(!shared){
                    for(var pair:index.entries().entrySet()){
                        var ref=pair.getValue();
                        var in=ref.inputs().stream().map(catalog::get).toList();
                        var out=ref.outputs().stream().map(catalog::get).toList();
                        if(!in.contains(null)&&!out.contains(null))
                            previous.put(pair.getKey(),new Entry(ref.key(),in,out,ref.stamp(),ref.mutations()));
                    }
                }
            }catch(Exception e){
                previous.clear();prior=null;restoredImages.clear();
                org.slf4j.LoggerFactory.getLogger(RunMemory.class).debug("Cannot restore verified cache",e);
            }
        }

        void persist(Path run){
            try{
                if(fresh.isEmpty() && savedImages.isEmpty() && (!shared || lastStamp==null || writes.isEmpty()))return;
                var entries=new TreeMap<String,Reference>();
                fresh.forEach((id,e)->entries.put(id,new Reference(e.key(),ids(e.inputs()),ids(e.outputs()),e.stamp(),e.mutations())));
                var index=new Index(1,runtime(editor),shared?ids(images):List.of(),shared?writes:Map.of(),shared?lastStamp:null,entries,savedImages);
                String json=Workflow.JSON.toJson(index);
                if(json.length()>8*1024*1024)return;
                Files.writeString(run.resolve(INDEX),json,StandardOpenOption.CREATE_NEW);
                var prefs=PathPrefs.getUserPreferences();
                prefs.put(preference(project.getPath(),name),run.getFileName()+"/"+hash(json));
                prefs.flush();
            }catch(Exception e){
                org.slf4j.LoggerFactory.getLogger(RunMemory.class).warn("Could not save workflow reuse index",e);
            }
        }

        boolean resume(List<ProjectImageEntry<BufferedImage>> input) {
            images=input;
            if(!shared || prior==null || prior.project()!=project || !name.equals(prior.name())
                    || !input.equals(prior.images()) || !entries().getImageList().containsAll(input))return false;
            try{
                boolean measured=false;
                if(graph.steps().stream().anyMatch(s->s.kind()==Workflow.Kind.PIXELS && !prior.writes().containsKey(s.id())))return false;
                for(var item:prior.writes().entrySet()){
                    var step=editor.step(item.getKey());
                    if(!item.getValue().equals(identity(project,editor,step)))return false;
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
                    || !entries().getImageList().containsAll(hit.outputs)) return null;
            try {
                if(!hit.key.equals(identity(project,graph,step)) || !hit.stamp.equals(stamp(input,hit.outputs))) return null;
                // A later step may have saved objects onto this exact output entry.
                // Reuse it only if the whole chain of those writes is still requested.
                for(var mutation:hit.mutations.entrySet()){
                    var later=graph.step(mutation.getKey());
                    if(!mutation.getValue().equals(identity(project,graph,later)))return null;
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
                    writes.put(step.id(),identity(project,graph,step));
                    return;
                }
                var stamp=stamp(input,output);
                if(stamp==null)return;
                String identity=identity(project,graph,step);
                if(!step.kind().producesProjectImages() && graph.links().stream().filter(l->l.target().equals(step.id())).map(Workflow.Link::source).distinct().count()==1){
                    // Only absorb writes along a single linear path. Forks are recomputed conservatively.
                    for(var pair:fresh.entrySet()){
                        var old=pair.getValue();
                        if(!old.outputs.equals(input) || !output.equals(input))continue;
                        var last=old.mutations.isEmpty()?pair.getKey():new ArrayList<>(old.mutations.keySet()).getLast();
                        var writers=graph.links().stream().filter(l->l.source().equals(last)).map(Workflow.Link::target)
                                .filter(id->switch(graph.step(id).kind()){
                                    case INTERACTIVE_ANALYSIS, PLATE_ANALYSIS, TRACK_ANALYSIS, COMPARE_SEGMENTATIONS, EXPORT, ANALYSIS -> false;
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
