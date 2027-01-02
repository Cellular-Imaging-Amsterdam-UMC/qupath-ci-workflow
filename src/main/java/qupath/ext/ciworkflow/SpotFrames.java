package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleConsumer;
import java.util.function.BooleanSupplier;

/** One movie reader per visible preview. Index objects by T once, decode pixels on demand. */
final class SpotFrames implements AutoCloseable {
    private final ImageServer<BufferedImage> server;
    private final JsonObject cfg;
    private final Map<Integer,List<PathObject>> objects=new HashMap<>();
    private final AtomicBoolean closed=new AtomicBoolean();
    final int count,initial;
    private int cachedTime=-1;
    private SpotPreview.Result cached;

    static boolean supports(Workflow.Step step){
        return !step.bypass() && (step.kind()==Workflow.Kind.SPOT_DETECTION || step.kind()==Workflow.Kind.SPOT_TRACKING);
    }

    private SpotFrames(ImageServer<BufferedImage> server,JsonObject cfg,Collection<PathObject> detections){
        this.server=server;
        this.cfg=cfg;
        count=WorkflowSpots.count(server,cfg);
        initial=SpotPreview.frame(cfg,count);
        String prefix=WorkflowSpots.prefix(cfg);
        boolean tracking=cfg.get("tracking").getAsBoolean();
        for(var obj:detections){
            if(!WorkflowSpots.owned(obj,prefix)||obj.getROI()==null)continue;
            if(tracking?!obj.getMeasurementList().containsKey(WorkflowSpots.ID):WorkflowSpots.trail(obj))continue;
            objects.computeIfAbsent(obj.getROI().getT(),k->new ArrayList<>()).add(obj);
        }
    }

    static SpotFrames saved(ProjectImageEntry<BufferedImage> entry,Workflow.Step step)throws Exception{
        var server=entry.getServerBuilder().build();
        try{
            return new SpotFrames(server,WorkflowSpots.settings(step.settings(),step.kind()==Workflow.Kind.SPOT_TRACKING),
                    entry.hasImageData()?entry.readHierarchy().getDetectionObjects():List.of());
        }catch(Exception|Error e){server.close();throw e;}
    }

    static SpotFrames calculate(ImageData<BufferedImage> sample,JsonObject cfg,BooleanSupplier stop,
                                DoubleConsumer progress)throws Exception{
        // Own the reader so closing the settings window never closes a worker's active stream.
        var builder=sample.getServer().getBuilder();
        if(builder==null)throw new IOException("Open a saved movie to preview.");
        var server=builder.build();
        try{
            var copy=new ImageData<>(server);
            if(cfg.get("tracking").getAsBoolean()){
                var spots=new ArrayList<PathObject>();
                String prefix=WorkflowSpots.prefix(cfg);
                for(var o:sample.getHierarchy().getDetectionObjects()){
                    WorkflowImageSettings.check(stop);
                    if(!WorkflowSpots.owned(o,prefix)||WorkflowSpots.trail(o))continue;
                    var clone=PathObjects.createDetectionObject(o.getROI(),o.getPathClass());
                    clone.getMetadata().putAll(o.getMetadata());
                    try(var m=clone.getMeasurementList()){m.putAll(o.getMeasurementList().asMap());}
                    spots.add(clone);
                }
                if(spots.isEmpty())throw new IllegalArgumentException("Run Spot Detection for this set before previewing links.");
                copy.getHierarchy().addObjects(spots);
            }
            var options=cfg.deepCopy();
            options.addProperty("framePrefix","");
            WorkflowImageSettings.check(stop);
            WorkflowSpots.process(copy,options,"preview","preview",stop,progress);
            return new SpotFrames(server,cfg,copy.getHierarchy().getDetectionObjects());
        }catch(Exception|Error e){server.close();throw e;}
    }

    synchronized SpotPreview.Result read(int t)throws IOException{
        if(closed.get()||t<0||t>=count)throw new IOException("Frame outside the active movie.");
        if(t!=cachedTime){
            var result=SpotPreview.draw(server,objects.getOrDefault(t,List.of()),cfg,t,t,true);
            var cal=server.getPixelCalibration();
            String time="";
            if(cal.nTimepoints()==server.nTimepoints()&&cal.getTimeUnit()!=null){
                double seconds=(cal.getTimepoint(t)-cal.getTimepoint(0))*cal.getTimeUnit().toNanos(1)/1e9;
                if(Double.isFinite(seconds)&&seconds>=0)time=String.format(Locale.ROOT," · %.2f s",seconds);
            }
            cached=new SpotPreview.Result(result.bytes(),result.caption()+time);
            cachedTime=t;
        }
        return cached;
    }

    public void close(){
        if(closed.compareAndSet(false,true))Thread.ofVirtual().start(()->{
            synchronized(this){
                cached=null;
                objects.clear();
                try{server.close();}catch(Exception ex){
                    org.slf4j.LoggerFactory.getLogger(SpotFrames.class).debug("Closing spot preview",ex);
                }
            }
        });
    }
}
