package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import static qupath.ext.ciworkflow.AnimationRecord.*;
import static qupath.ext.ciworkflow.Workflow.*;

/** All file lookups are relative to the selected run. Never mix results from different runs. */
final class AnimationRun {
    record Input(String step, Ref ref) {
        @Override public String toString(){return ref.name()+"   ·   #"+ref.id();}
    }
    final Workflow graph;
    final Path run;
    final String name;
    final List<Input> inputs=new ArrayList<>();
    final Map<String,List<Ref>> refs=new LinkedHashMap<>();
    final Map<String,String> states=new HashMap<>();
    final Map<String,ProjectImageEntry<BufferedImage>> entries=new HashMap<>();
    final boolean legacy,analysisOnly,compact;
    private int expectedLayers,savedLayers;

    String overlaySummary(){
        if(legacy)return "Older run. Available object overlays are reconstructed from current project data.";
        if(expectedLayers==0)return "Saved workflow and recorded step references.";
        return savedLayers+" / "+expectedLayers+" recorded overlays"+
                (savedLayers==expectedLayers?".":compact?". Missing snapshots will be omitted.":
                ". Missing overlays may use current project objects.");
    }
    final Map<String,Design> design=new HashMap<>();
    Design design(Input item) {
        var saved=design.get(item.ref().id());
        if(saved!=null)return saved;
        var entry=entry(item.ref());
        return entry==null?new Design("","",""):Design.forEntry(entry);
    }

    AnimationRun(Project<BufferedImage> project,String filename,Path path)throws IOException{
        WorkflowRunDirectory.requireRun(project.getPath(),filename,path);
        run=path;
        name=WorkflowRunDirectory.name(filename);
        graph=Workflow.read(path.resolve("workflow.json"));
        analysisOnly=Files.exists(path.resolve("analysis-only.txt"));
        if(Files.exists(path.resolve("error.txt")))throw new IOException("Choose a completed run. This one stopped with an error.");
        var origin=graph.separateFields()?WorkflowRunDirectory.fieldProject(project.getPath(),filename,false):project;
        if(origin!=null)for(var e:origin.getImageList())entries.put(e.getID(),e);
        var index=path.resolve(FILE);
        legacy=!regular(index);
        if(legacy){compact=false;loadLegacy();}
        else try(var zip=new ZipFile(index.toFile())){
            var data=GSON.fromJson(text(zip,"index.json",32_000_000),Index.class);
            if(data==null||(data.version()!=1&&data.version()!=2))throw new IOException("Unsupported animation index.");
            compact=data.version()==2;
            for(var step:graph.steps())if(hasLayer(step)&&!step.bypass()){
                for(var ref:data.steps().getOrDefault(step.id(),List.of())){
                    expectedLayers++;
                    if(!ref.overlay().isBlank()&&zip.getEntry(ref.overlay())!=null)savedLayers++;
                }
            }
            refs.putAll(data.steps());
            states.putAll(data.states());
            if(data.design()!=null)design.putAll(data.design());
        }
        for(var step:graph.steps())if(step.kind().isSource()){
            for(var ref:refs.getOrDefault(step.id(),List.of()))inputs.add(new Input(step.id(),ref));
        }
        if(analysisOnly){
            inputs.clear();
            for(var s:graph.steps())if(s.kind().analysisArchive()&&WorkflowRunDirectory.archive(path,s.id())!=null){
                inputs.add(new Input(s.id(),new Ref("results","results","Saved results","","")));
                break;
            }
        }
        if(inputs.isEmpty())throw new IOException("No recorded input images. Run the workflow again to record its sources.");
    }

    private void loadLegacy()throws IOException{
        var summary=run.resolve("run-summary.json");
        if(regular(summary)&&Files.size(summary)<4_000_000){
            var obj=JsonParser.parseString(Files.readString(summary)).getAsJsonObject();
            if(obj.has("state")&&!"Finished".equals(obj.get("state").getAsString()))throw new IOException("Select a finished run.");
            if(obj.has("steps"))obj.getAsJsonObject("steps").entrySet().forEach(e->
                    states.put(e.getKey(),e.getValue().getAsJsonObject().get("state").getAsString()));
        }
        var file=run.resolve("preview-entries.json");
        var saved=regular(file)&&Files.size(file)<16_000_000?JsonParser.parseString(Files.readString(file)).getAsJsonObject():new JsonObject();
        for(var step:graph.steps()){
            var list=new ArrayList<Ref>();
            if(saved.has(step.id()))for(var el:saved.getAsJsonArray(step.id())){
                var a=el.getAsJsonArray();
                String key=a.get(0).getAsString();
                list.add(new Ref(key,key,a.get(1).getAsString(),"",""));
            }
            if(step.kind()==Kind.INPUT && list.isEmpty() && step.settings().has("projectImages"))
                for(var v:step.settings().getAsJsonArray("projectImages")){
                    var ob=v.getAsJsonObject();
                    var key=ob.get("id").getAsString();
                    list.add(new Ref(key,key,ob.get("name").getAsString(),"",""));
                }
            if(!list.isEmpty())refs.put(step.id(),list);
        }
    }

    static boolean regular(Path file)throws IOException{
        return Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)&&file.toRealPath().equals(file);
    }

    static String text(ZipFile zip,String key,int limit)throws IOException{
        var item=zip.getEntry(key);
        if(item==null||item.getSize()<0||item.getSize()>limit)throw new IOException("Missing or oversized archive item.");
        try(var in=zip.getInputStream(item)){
            var bytes=in.readNBytes(limit+1);
            if(bytes.length>limit)throw new IOException("Oversized item.");
            return new String(bytes,StandardCharsets.UTF_8);
        }
    }

    ProjectImageEntry<BufferedImage> entry(Ref r){
        var e=entries.get(r.id());
        return e!=null && e.getImageName().equals(r.name())?e:null;
    }

    Path folder(Step s)throws IOException{
        var dir=run.resolve(s.id());
        return Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)&&dir.toRealPath().equals(dir)?dir:null;
    }

    Path data(Ref ref)throws IOException{
        if(ref.file().isBlank())return null;
        var path=run.resolve(ref.file()).normalize();
        if(!path.startsWith(run)||!Files.exists(path)||!path.toRealPath().equals(path))return null;
        return path;
    }

    Layer overlay(Ref r)throws IOException{
        if(r.overlay().isBlank() || !regular(run.resolve(FILE)))return null;
        try(var zip=new ZipFile(run.resolve(FILE).toFile())){
            if(compact)return AnimationLayers.read(zip,r.overlay());
            return GSON.fromJson(text(zip,r.overlay(),4_000_000),Layer.class);
        }
    }

    List<Ref> matching(Step step,Input input)throws IOException{
        var all=refs.getOrDefault(step.id(),List.of());
        var selected=all.stream().filter(r->r.origin().equals(input.ref.id())).toList();
        if(!legacy)return selected;
        if(!selected.isEmpty())return selected;
        // A single-image run may have removed derived project entries. Only use unambiguous outputs.
        if(inputs.size()!=1)return List.of();
        if(!all.isEmpty())return all;
        var dir=folder(step);
        if(dir==null || !step.kind().producesProjectImages())return List.of();
        List<Ref> found=new ArrayList<>();
        Files.walkFileTree(dir,Set.of(),3,new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path p,java.nio.file.attribute.BasicFileAttributes attrs)throws IOException{
                if(!p.toRealPath().equals(p))return FileVisitResult.SKIP_SUBTREE;
                var file=p.getFileName().toString();
                if(file.toLowerCase(Locale.ROOT).endsWith(".ome.zarr")){
                    found.add(new Ref(input.ref.id(),"",file,run.relativize(p).toString(),""));
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return found;
    }
}
