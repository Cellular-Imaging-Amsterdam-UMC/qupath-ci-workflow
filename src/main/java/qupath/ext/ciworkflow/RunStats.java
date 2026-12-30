package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.objects.PathObject;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import static qupath.ext.ciworkflow.Workflow.*;

/** Run-local observations. The UI receives only bounded summaries, never scripts or file lists. */
final class RunStats {
    private final Map<String,JsonObject> steps=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String,Set<String>> seen=new HashMap<>();
    private final Set<String> columns=new HashSet<>();
    private final Set<String> dataColumns=new HashSet<>();
    private long annotations, detections, missingValues;
    private boolean observed;
    private long start,adapterStart,objects;
    private double read,measure,write,adapter;
    private String current;
    private JsonObject row;
    private static final ThreadLocal<RunStats> ACTIVE=new ThreadLocal<>();
    static void elapsed(String phase,long since){
        var stats=ACTIVE.get();
        if(stats==null)return;
        double sec=(System.nanoTime()-since)/1e9;
        switch(phase){
            case "read" -> stats.read+=sec;
            case "measure" -> stats.measure+=sec;
            case "write" -> stats.write+=sec;
        }
    }
    void begin(Step s){
        end();
        ACTIVE.set(this);
        start=System.nanoTime();current=s.id();row=new JsonObject();columns.clear();
        read=measure=write=adapter=0;objects=0;adapterStart=0;
        annotations=detections=missingValues=0;
        observed=false;
        dataColumns.clear();
    }
    void beginAdapter(){adapterStart=System.nanoTime();}
    void endAdapter(){if(adapterStart!=0){adapter=(System.nanoTime()-adapterStart)/1e9;adapterStart=0;}}
    void number(String key,long n){row.addProperty(key,n);}
    void end(){
        if(current==null)return;
        endAdapter();
        row.addProperty("seconds",(System.nanoTime()-start)/1e9);
        if(read>0)row.addProperty("read",read);
        if(write>0)row.addProperty("write",write);
        if(measure>0)row.addProperty("measure",measure);
        if(adapter>0)row.addProperty("processing",Math.max(0,adapter-read-measure-write));
        steps.put(current,row);
        current=null;ACTIVE.remove();
    }
    JsonObject snapshot(){return JSON.toJsonTree(steps).getAsJsonObject();}
    // Collect the hierarchy before the renderer filters it to step-specific outlines.
    // These are entry totals, not the number of objects created by the current step.
    static void hierarchyObserved() {
        var stats=ACTIVE.get();
        if(stats!=null)stats.observed=true;
    }

    static void observe(PathObject object) {
        var stats=ACTIVE.get();
        if(stats==null)return;
        if(object.isAnnotation())stats.annotations++;
        else if(object.isDetection())stats.detections++;
        else return;
        stats.dataColumns.addAll(object.getMeasurementList().getNames());
    }

    static void missingMeasurement() {
        var stats=ACTIVE.get();
        if(stats!=null)stats.missingValues++;
    }

    static void count(PathObject object){
        var stats=ACTIVE.get();
        if(stats==null||object.getROI()==null)return;
        stats.objects++;
        stats.columns.addAll(object.getMeasurementList().getNames());
    }
    void record(Step step,Collection<ProjectImageEntry<BufferedImage>> outputs){
        if(HeadlessWorkflow.bilayers() && !HeadlessWorkflow.animate())AnimationRecord.countsOnly(step,outputs);
        var ids=new HashSet<String>();
        for(var e:outputs)ids.add(e.getID());
        seen.put(step.id(),ids);
        number("images",ids.size());
        if (observed) {
            number("annotations",annotations);
            number("detections",detections);
            number("measurementColumns",dataColumns.size());
        }
        if (missingValues>0) number("missingMeasurementValues", missingValues);
        if(!step.bypass() && (AnimationRecord.hasLayer(step)||step.kind()==Kind.TRACKASTRA||step.importsHcsCells())){
            number("objects",objects);number("columns",columns.size());
        }
    }
    void routed(Workflow graph,Step step,Set<String> selected){
        var routes=new JsonObject();int omitted=0;
        for(var l:graph.links())if(l.target().equals(step.id()) && l.port()!=Port.RESULTS){
            var prior=seen.get(l.source());
            if(prior!=null){
                int different=(int)selected.stream().filter(id->!prior.contains(id)).count();
                if(different>0){routes.addProperty(l.source(),different);omitted=Math.max(omitted,different);}
            }
        }
        if(omitted>0)row.add("otherBranches",routes);
    }
    void files(Path folder,Path archive,Kind kind){
        try{
            if(archive!=null && Files.isRegularFile(archive))try(var zip=new ZipFile(archive.toFile())){
                number("results",zip.stream().filter(e->!e.isDirectory()&&e.getName().startsWith("results/")).count());
                number("archiveBytes",Files.size(archive));
            }
            if(kind==Kind.SEGMENTATION && Files.isRegularFile(folder.resolve("segmentation-metrics.json"))){
                var data=JsonParser.parseString(Files.readString(folder.resolve("segmentation-metrics.json"))).getAsJsonObject();
                read=data.get("read").getAsDouble();measure=data.get("measurements").getAsDouble();write=data.get("write").getAsDouble();
                if(data.has("overlapSeconds") && data.get("overlapSeconds").getAsDouble()>0){
                    double overlap=Math.min(measure,data.get("overlapSeconds").getAsDouble());
                    row.addProperty("measurementWall",measure);
                    row.addProperty("overlap",overlap);
                    measure-=overlap;
                }
                int empty=0;for(var item:data.getAsJsonArray("images"))
                    for(var count:item.getAsJsonObject().getAsJsonObject("detectionsByFrame").entrySet())
                        if(count.getValue().getAsInt()==0)empty++;
                number("emptyFrames",empty);
            }
            if(kind==Kind.TRACKASTRA){
                var totals=new JsonObject();
                for(var name:List.of("tracks","short","early","gaps","jumps"))totals.addProperty(name,0L);
                int files=0;
                try(var dirs=Files.newDirectoryStream(folder,"image-*")){
                    for(var dir:dirs){
                        var file=dir.resolve("track-quality.json");
                        if(!Files.isRegularFile(file))continue;
                        var qc=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                        for(var key:totals.keySet())totals.addProperty(key,totals.get(key).getAsLong()+qc.get(key).getAsLong());
                        files++;
                    }
                }
                if(files>0)row.add("tracks",totals);
            }
            if(kind==Kind.UNMIX){
                var checks=new JsonArray();
                try(var files=Files.newDirectoryStream(folder,"*.zarr.json")){
                    for(var file:files){
                        var data=JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                        if(data.has("validation"))for(var item:data.getAsJsonArray("validation")){
                            if(checks.size()>=8)break;
                            var pair=item.getAsJsonObject();pair.addProperty("file",file.getFileName().toString());checks.add(pair);
                        }
                        if(checks.size()>=8)break;
                    }
                }
                if(!checks.isEmpty())row.add("spectral",checks);
            }
            if(kind==Kind.EXPORT||kind==Kind.SAVE_RESULTS){
                try(var paths=Files.walk(folder)){
                    var sizes=paths.filter(Files::isRegularFile).mapToLong(f->{try{return Files.size(f);}catch(Exception e){return 0;}}).summaryStatistics();
                    number("files",sizes.getCount());number("bytes",sizes.getSum());
                }
            }
        }catch(Exception e){row.addProperty("note","A detailed result summary is unavailable.");}
    }
    void save(Path folder){
        if(folder==null)return;
        try{Files.writeString(folder.resolve("step-statistics.json"),JSON.toJson(steps));}
        catch(Exception ex){org.slf4j.LoggerFactory.getLogger(RunStats.class).warn("Cannot save step statistics",ex);}
    }
    static JsonObject latest(Path project,String filename,Workflow graph){
        try{
            for(var run:WorkflowRunDirectory.history(project,filename)){
                if(!Files.isRegularFile(run.resolve("step-statistics.json")))continue;
                var saved=Workflow.read(run.resolve("workflow.json"));
                if(!saved.links().equals(graph.links())||!structure(saved).equals(structure(graph)))return null;
                return load(run);
            }
        }catch(Exception ignored){}
        return null;
    }
    private static List<?> structure(Workflow graph){
        return graph.steps().stream().map(s->List.of(s.id(),s.kind(),s.settings(),s.bypass())).toList();
    }
    static JsonObject load(Path run){
        try{
            var path=run.resolve("step-statistics.json");
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)&&Files.size(path)<2_000_000L)
                return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        }catch(Exception ignored){}
        return new JsonObject();
    }
}
