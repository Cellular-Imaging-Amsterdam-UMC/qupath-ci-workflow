package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.*;
import qupath.lib.images.writers.ome.zarr.PyramidalOMEZarrWriter;
import qupath.lib.objects.PathObjectTools;
import qupath.lib.projects.*;
import qupath.lib.regions.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

import static qupath.ext.ciworkflow.Workflow.*;

/** A test gets its own project, data, classifiers, run directory and result archives. */
final class WorkflowTrial {
    record Request(String source, String entry, String well, String until, int x, int y, int width, int height,
                   int first, int last, boolean scripts) {}
    record Preview(String id,String label,int images,int detections,int annotations,String photo,
                   List<MeasurementPreview.Row> measurements) {}
    private final String token=UUID.randomUUID().toString();
    private final AtomicBoolean cancelled=new AtomicBoolean();
    private final Map<String,byte[]> images=new ConcurrentHashMap<>();
    private final List<Preview> previews=new CopyOnWriteArrayList<>();
    private volatile String status="Copying test input…";
    private volatile WorkflowRun run;
    private volatile boolean busy=true;
    private volatile String error="";
    private volatile Path root;
    private volatile List<String> excluded=List.of();
    private volatile String scope="";
    private volatile boolean discarded;

    boolean busy(){return busy;}
    Path directory(){return root;}
    Map<String,byte[]> photos(){return images;}
    void cancel(){cancelled.set(true);var job=run;if(job!=null)job.cancel();}
    Path result(String id){return run==null?null:run.resultsArchive(id);}
    Path report(String id){return run==null?null:run.qualityReport(id);}
    JsonObject state(){
        var job=run;
        var json=job==null?new JsonObject():job.snapshot();
        if(job==null){json.addProperty("overall",0);json.addProperty("state","Preparing");}
        if(!error.isBlank())json.addProperty("state",cancelled.get()?"Stopped":"Failed");
        json.addProperty("busy",busy);
        json.addProperty("detail",error.isBlank()?status:error);
        json.add("previews",JSON.toJsonTree(previews));
        json.add("excluded",JSON.toJsonTree(excluded));
        json.addProperty("scope",scope);
        json.addProperty("token",token);
        return json;
    }

    static Workflow plan(Workflow graph,Request request,List<String> excluded){
        var source=graph.step(request.source());
        if(!source.kind().isSource())throw new IllegalArgumentException("Select a workflow source.");
        if(request.until()!=null && !request.until().isBlank())graph=graph.through(request.until());
        var steps=new ArrayList<Step>();
        var ids=new HashSet<String>();
        for(var id:graph.layoutOrder()){
            var step=graph.step(id);
            if(step.kind().isSource() && !step.id().equals(source.id()))continue;
            var incoming=graph.links().stream().filter(l->l.target().equals(id)).toList();
            boolean unsafe=step.kind()==Kind.OMERO_RESULTS ||
                    (!request.scripts()&&!step.bypass()&&(step.kind()==Kind.GROOVY || step.kind()==Kind.ANALYSIS));
            if(unsafe || !step.kind().isSource() && (incoming.isEmpty() || incoming.stream().anyMatch(l->!ids.contains(l.source())))){
                excluded.add(step.kind().label+" · "+id);
                continue;
            }
            var cfg=step.settings().deepCopy();
            if(step.kind()==Kind.HCS_PLATE) {
                var wells=cfg.getAsJsonObject("wells");
                var selected=wells==null?null:wells.getAsJsonObject(request.well());
                if(selected==null || !selected.has("selected") || !selected.get("selected").getAsBoolean())
                    throw new IllegalArgumentException("Choose a selected well.");
                for(var value:wells.entrySet()) value.getValue().getAsJsonObject().addProperty("selected",value.getKey().equals(request.well()));
            }
            if(step.kind().offersRetention())cfg.addProperty(KEEP_OUTPUT,true);
            steps.add(new Step(id,step.kind(),step.x(),step.y(),cfg,step.bypass()));
            ids.add(id);
        }
        if(steps.size()<2) throw new IllegalArgumentException("No processing steps for this source. Select another end step or review the script option.");
        var result=new Workflow(1,steps,graph.links().stream().filter(l->ids.contains(l.target())).toList(),graph.editor());
        result.order();
        return result;
    }

    void execute(Workflow graph,Project<BufferedImage> original,List<ProjectImageEntry<BufferedImage>> selected,
                 Request request,Runnable changed) {
        try {
            var skipped=new ArrayList<String>();
            var tested=plan(graph,request,skipped);
            if(tested.has(Kind.HCS_PLATE))scope="Well "+request.well()+" · selected replicates";
            excluded=List.copyOf(skipped);
            for(var step:tested.steps()){
                String problem=WorkflowRun.settingsProblem(step);
                if(problem!=null)throw new IOException(step.kind().label+" · "+problem);
            }
            WorkflowImageSettings.check(cancelled::get);
            root=Files.createTempDirectory("qupath-ci-test-");
            var project=Projects.createProject(root.toFile(),BufferedImage.class);
            HeadlessWorkflow.stageClassifiers(original.getPath().getParent(),root);
            var input=new ArrayList<ProjectImageEntry<BufferedImage>>();
            if(tested.has(Kind.INPUT)){
                var entry=selected.stream().filter(e->e.getID().equals(request.entry())).findFirst()
                        .orElseThrow(()->new IOException("Select a project image for the test."));
                input.add(copy(entry,project,request));
            }
            project.syncChanges();
            WorkflowImageSettings.check(cancelled::get);
            status="Testing the workflow";
            var runner=new WorkflowRun(null,project,tested,"Test",input,changed);
            run=runner;
            runner.trialPreview=this::capture;
            if(cancelled.get())runner.cancel();
            var summary=runner.executeHeadless();
            status=summary.get("message").getAsString();
            if(summary.has("output"))Files.writeString(Path.of(summary.get("output").getAsString()).resolve("run-summary.json"),JSON.toJson(summary));
            runner.series.close();
        }catch(Exception|LinkageError ex) {
            error=cancelled.get()?"Test cancelled":Objects.toString(ex.getMessage(),ex.toString());
        }finally{
            busy=false;
            if(discarded)clean();
            changed.run();
        }
    }

    private ProjectImageEntry<BufferedImage> copy(ProjectImageEntry<BufferedImage> entry,Project<BufferedImage> project,Request req)throws Exception{
        var original=entry.readImageData();
        try(var server=original.getServer()){
            int w=req.width()>0?req.width():server.getWidth(),h=req.height()>0?req.height():server.getHeight();
            if(req.x()==-1)w=Math.min(server.getWidth(),w);
            if(req.y()==-1)h=Math.min(server.getHeight(),h);
            int x=req.x()==-1?(server.getWidth()-w)/2:req.x(),y=req.y()==-1?(server.getHeight()-h)/2:req.y();
            int first=req.first()-1,last=req.last()==0?server.nTimepoints():req.last();
            if(x<0 || y<0 || w>server.getWidth()-x || h>server.getHeight()-y || first<0 || last<=first || last>server.nTimepoints())
                throw new IOException("Crop or frame range is outside the selected image.");
            scope=entry.getImageName()+" · "+w+" × "+h+" · T "+(first+1)+(last>first+1?"–"+last:"");
            var builder=new TransformedServerBuilder(server);
            if(w!=server.getWidth() || h!=server.getHeight()) builder.crop(ImageRegion.createInstance(x,y,w,h,0,0));
            if(first!=0||last!=server.nTimepoints())builder.slice(0,server.nZSlices(),first,last);
            var sample=builder.build();
            Path path=root.resolve("input.ome.zarr");
            try {
                long bytes=(long)w*h*server.nChannels()*server.getPixelType().getBytesPerPixel()*server.nZSlices()*(last-first);
                if(bytes>Files.getFileStore(root).getUsableSpace())throw new IOException("Insufficient temporary disk space. Choose a smaller region.");
                new PyramidalOMEZarrWriter.Builder(sample).tileSize(Math.min(1024,Math.max(w,h))).downsamples(1)
                        .onProgress(p->{if(cancelled.get())throw new CancellationException();}).build(path.toString()).writeImage();
                WorkflowImageSettings.check(cancelled::get);
                WorkflowAcquisition.copy(server,path,new int[0]);
                WorkflowTiming.write(path,sample.getPixelCalibration(),last-first);
            }finally{if(sample!=server)sample.close();}
            try(var exported=ImageServers.buildServer(path.toUri())){
                if(exported.getWidth()!=w||exported.getHeight()!=h||exported.nTimepoints()!=last-first
                        || exported.nZSlices()!=server.nZSlices()||exported.nChannels()!=server.nChannels())
                    throw new IOException("Test copy has different dimensions.");
                var copy=project.addImage(exported.getBuilder());
                copy.setImageName(entry.getImageName());
                copy.getMetadata().putAll(entry.getMetadata());
                var data=copy.readImageData();
                try(var input=data.getServer()){
                    data.setImageType(original.getImageType());
                    if(original.getColorDeconvolutionStains()!=null)data.setColorDeconvolutionStains(original.getColorDeconvolutionStains());
                    WorkflowTiming.restore(path,data);
                    var hierarchy=original.getHierarchy();
                    if(first==0 && last==server.nTimepoints() && w==server.getWidth() && h==server.getHeight()){
                        data.getHierarchy().setHierarchy(hierarchy);
                    }else{
                        var translated=AffineTransform.getTranslateInstance(-x,-y);
                        for(var object:hierarchy.getFlattenedObjectList(null)){
                            var roi=object.getROI();
                            if(roi==null||roi.getT()<first||roi.getT()>=last)continue;
                            if(roi.getBoundsX()<x||roi.getBoundsY()<y||roi.getBoundsX()+roi.getBoundsWidth()>x+w||roi.getBoundsY()+roi.getBoundsHeight()>y+h)continue;
                            var obj=PathObjectTools.transformObject(object,translated,true,true);
                            if(first>0)obj=PathObjectTools.updatePlane(obj,ImagePlane.getPlane(roi.getZ(),roi.getT()-first),true,true);
                            data.getHierarchy().addObject(obj,false);
                        }
                        data.getHierarchy().resolveHierarchy();
                    }
                    copy.saveImageData(data);
                }
                return copy;
            }
        }
    }

    private void capture(Step step,Collection<ProjectImageEntry<BufferedImage>> entries,Path archive) {
        var entry=entries.stream().findFirst().orElse(null);
        int detections=0,annotations=0;
        var key=token+"-"+step.id();
        List<MeasurementPreview.Row> rows=List.of();
        try{
            if(entry!=null && entry.hasImageData()){
                var tree=entry.readHierarchy();
                detections=tree.getDetectionObjects().size();annotations=tree.getAnnotationObjects().size();
            }
            if(entry!=null && MeasurementPreview.supports(step))rows=MeasurementPreview.read(entry,step).stream().limit(12).toList();
            var preview=StepPreview.render(entry,archive,step,step.kind().isSource(),null);
            if(preview!=null)images.put(key,preview);
        }catch(Exception e){org.slf4j.LoggerFactory.getLogger(WorkflowTrial.class).debug("No trial preview",e);}
        previews.add(new Preview(step.id(),step.kind().label,entries.size(),detections,annotations,images.containsKey(key)?key:null,rows));
    }

    void discard(){discarded=true;cancel();if(!busy)Thread.ofVirtual().start(this::clean);}
    private synchronized void clean(){
        var dir=root;
        if(dir==null)return;
        root=null;
        try (var files=Files.walk(dir)){
            for(var p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
        } catch(IOException ex){org.slf4j.LoggerFactory.getLogger(WorkflowTrial.class).warn("Could not remove temporary test project {}",dir,ex);}
    }
}
