package qupath.ext.ciworkflow;

import com.google.gson.*;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.*;
import qupath.lib.projects.*;

import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import static qupath.ext.ciworkflow.Workflow.*;

/** Read-only preflight. Only source pixels are sampled; derived images are never generated here. */
final class WorkflowAudit {
    record Finding(String level,String step,String message){}
    record Input(String name,String details,List<Finding> findings){}
    record Profile(List<String> channels,int z,int t,boolean calibrated,boolean timed,boolean original){}
    private final List<Finding> common=new ArrayList<>();
    private final List<Input> rows=new ArrayList<>();
    private final BooleanSupplier stop;
    private double inputBytes,outputBytes,biggestPlane;
    private final Map<String,ExportPlan> exports=new LinkedHashMap<>();
    private static final class ExportPlan{
        long inputs,tables,layers,stores;
        double pixels,labels,csv;
        boolean provisional;
        void add(JsonObject cfg,Profile p,int weight,double area,ImageData<BufferedImage> data,Set<String> names,boolean changes){
            inputs+=weight;
            int masks=0;
            if("true".equals(text(cfg,"annotations")))masks++;
            if("true".equals(text(cfg,"detectionLabels")))masks++;
            layers+=(long)weight*masks;tables+=(long)weight*masks;
            boolean image="true".equals(text(cfg,"images"));
            stores+=(long)weight*(image?1:masks);
            if(image)pixels+=weight*area*4*p.z*p.t*p.channels.size();
            labels+=weight*area*4*p.z*p.t*masks;
            for(String key:List.of("annotationMeasurements","detectionMeasurements")){
                if(!"true".equals(text(cfg,key)))continue;
                tables+=weight;
                int rows=key.startsWith("annotation")?data.getHierarchy().getAnnotationObjects().size():data.getHierarchy().getDetectionObjects().size();
                if(changes || rows==0)provisional=true;
                else csv+=weight*(double)rows*(100+names.size()*16);
            }
        }
    }
    private long free;
    private int unreadable,fieldCount;
    private WorkflowAudit(BooleanSupplier stop){this.stop=stop;}

    static JsonObject inspect(Workflow graph, Project<BufferedImage> project, List<ProjectImageEntry<BufferedImage>> entries,
                              BooleanSupplier stop,Consumer<String> progress) {
        var audit=new WorkflowAudit(stop);
        audit.read(graph,project,entries,progress);
        var state=JSON.toJsonTree(Map.of("common",audit.common,"rows",audit.rows,"unreadable",audit.unreadable,
                "inputBytes",audit.inputBytes,"outputBytes",audit.outputBytes,"free",audit.free,
                "maxHeap",Runtime.getRuntime().maxMemory(),"planeBytes",audit.biggestPlane)).getAsJsonObject();
        state.addProperty("status","Complete");
        state.addProperty("fieldCount",audit.fieldCount);
        state.add("exports",JSON.toJsonTree(audit.exports));
        return state;
    }
    private static String text(JsonObject obj,String key){
        return obj.has(key)&&obj.get(key).isJsonPrimitive()?obj.get(key).getAsString():"";
    }
    static List<String> wells(Step step){
        if(!(step.settings().get("wells") instanceof JsonObject wells))return List.of();
        return wells.entrySet().stream().filter(e->e.getValue() instanceof JsonObject well &&
                text(well,"selected").equalsIgnoreCase("true")).map(Map.Entry::getKey).sorted().toList();
    }
    private void read(Workflow graph,Project<BufferedImage> project,List<ProjectImageEntry<BufferedImage>> entries,Consumer<String> progress){
        try {
            var path=project.getPath().getParent();
            free=Files.getFileStore(path).getUsableSpace();
            if(!Files.isWritable(path))common.add(new Finding("error","","Project directory is read-only."));
        }catch(Exception e){common.add(new Finding("warning","","Cannot estimate project disk space."));}
        for(var step:graph.steps()){
            WorkflowImageSettings.check(stop);
            if(step.bypass())continue;
            String id=step.id();
            var cfg=step.settings();
            String problem=WorkflowRun.settingsProblem(step);
            if(problem!=null)common.add(new Finding("error",id,problem));
            if(step.needsSettings())continue;
            try{
                if(step.kind()==Kind.PIXELS && !project.getPixelClassifiers().getNames().contains(text(cfg,"classifier")))
                    common.add(new Finding("error",id,"Missing project pixel classifier."));
                if(step.kind()==Kind.OBJECT_CLASSIFIER && !text(cfg,"classifier").isBlank()
                        && !project.getObjectClassifiers().getNames().contains(text(cfg,"classifier")) && !Files.isRegularFile(Path.of(text(cfg,"classifier"))))
                    common.add(new Finding("error",id,"Missing object classifier."));
                if(step.kind()==Kind.TRACKASTRA){
                    var base=System.getenv("QUPATH_BASE");
                    var models=System.getenv("CI_TRACKASTRA_MODELS");
                    if(models!=null||base!=null){
                        var folder=(models==null?Path.of(base,"models","trackastra"):Path.of(models)).resolve(text(cfg,"model"));
                        for(String file:List.of("download.json","model.pt","config.yaml","train_config.yaml"))
                            if(!Files.isRegularFile(folder.resolve(file)))common.add(new Finding("error",id,"Missing tracking file · "+file));
                    }else common.add(new Finding("warning",id,"Use Validate model to check the local Trackastra cache."));
                }
                for(String key:List.of("python","model","weights","classifierFile")){
                    String path=text(cfg,key);
                    if(!path.isBlank() && Path.of(path).isAbsolute() && !Files.isReadable(Path.of(path)))
                        common.add(new Finding("error",id,"Cannot read "+key+" · "+path));
                }
                if(step.kind()==Kind.HCS_PLATE_QUALITY && !graph.has(Kind.HCS_PLATE) && !entries.isEmpty() &&
                        entries.stream().noneMatch(e->e.getMetadata().containsKey("HCS well")))
                    common.add(new Finding("warning",id,"No HCS position metadata. Choose original plate fields for Plate Quality."));
                if(step.kind()==Kind.ANALYSIS && (text(cfg,"script").isBlank() ||
                        cfg.has("scriptName")&&!text(cfg,"scriptName").toLowerCase(Locale.ROOT).matches(".+[.](py|r|groovy)")))
                    common.add(new Finding("error",id,"Choose a non-empty Python, R or Groovy script."));
                if(step.kind()==Kind.PIXELS && "CURRENT_SELECTION".equals(text(cfg,"region")))
                    common.add(new Finding("warning",id,"Current selection requires an open viewer and selected regions for each input."));
                if(step.kind()==Kind.GROOVY||step.kind()==Kind.ANALYSIS)
                    common.add(new Finding("note",id,"Review the script and its file access before execution."));
                if(step.kind()==Kind.OMERO_RESULTS)
                    common.add(new Finding("warning",id,"Check the remote destination and login. Test mode never sends to OMERO."));
                if (step.kind()==Kind.INPUT) WorkflowImageObjects.Options.read(cfg);
            }catch(Exception ex){common.add(new Finding("warning",id,reason(ex)));}
        }
        var order=graph.layoutOrder().stream().map(graph::step).toList();
        var ancestors=new HashMap<String,Set<String>>();
        for(var step:order)ancestors.put(step.id(),graph.upstreamIds(step.id()));
        for(var source:order){
            if(!source.kind().isSource())continue;
            var steps=order.stream().filter(s->ancestors.get(s.id()).contains(source.id())).toList();
            if(source.kind()==Kind.INPUT){
                if(entries.isEmpty())common.add(new Finding("error",source.id(),"Choose images first."));
                for(var entry:entries){
                    WorkflowImageSettings.check(stop);
                    progress.accept("Reading "+entry.getImageName());
                    try{inspectImage(graph,steps,entry.getImageName(),entry.readImageData(),1);}
                    catch(Exception ex){unreadable(source,entry.getImageName(),ex);}
                }
            }else{
                common.add(new Finding("note",source.id(),"HCS checks sample the first readable field of each selected well. Run Plate Quality for full coverage."));
                Map<?,?> counts=null;
                try{
                    counts=(Map<?,?>)WorkflowRun.adapter(source.kind()).getMethod("fieldCounts",JsonObject.class,BooleanSupplier.class)
                            .invoke(null,source.adapterSettings(),stop);
                }catch(Exception ex){
                    common.add(new Finding("warning",source.id(),"Field counts unavailable. Storage covers examples only. Check CI HCS 0.1.21 or later."));
                }
                for(String well:wells(source)){
                    int weight=counts==null?1:counts.get(well) instanceof Number n?n.intValue():0;
                    if(weight<1){
                        common.add(new Finding("error",source.id(),"No available fields in selected well "+well));continue;
                    }
                    if(counts!=null)fieldCount+=weight;
                    WorkflowImageSettings.check(stop);
                    progress.accept("Reading well "+well);
                    var settings=source.settings().deepCopy();
                    for(var row:settings.getAsJsonObject("wells").entrySet())
                        row.getValue().getAsJsonObject().addProperty("selected",row.getKey().equals(well));
                    try{inspectImage(graph,steps,"Well "+well+(counts==null?"":" · "+weight+" fields"),WorkflowRun.hcsExample(new Step(source.id(),source.kind(),0,0,settings)),weight);}
                    catch(Exception ex){unreadable(source,well,ex);}
                }
            }
        }
        if(free>0 && outputBytes>free)common.add(new Finding("warning","","Estimated uncompressed output exceeds the free project space."));
        if(biggestPlane>Runtime.getRuntime().maxMemory()/3.0)common.add(new Finding("warning","","One Float32 plane is large relative to the Java heap. Try a crop first."));
    }
    private static String reason(Throwable t){
        while(t.getCause()!=null && t instanceof java.lang.reflect.InvocationTargetException)t=t.getCause();
        return Objects.toString(t.getMessage(),t.getClass().getSimpleName());
    }
    private void unreadable(Step source,String name,Exception e){
        WorkflowImageSettings.check(stop);unreadable++;
        rows.add(new Input(name,"Unavailable",List.of(new Finding("error",source.id(),reason(e)))));
    }
    private void inspectImage(Workflow graph,List<Step> steps,String name,ImageData<BufferedImage> data,int weight)throws Exception {
        try(var server=data.getServer()){
            var findings=new ArrayList<Finding>();
            var cal=server.getPixelCalibration();
            var channels=server.getMetadata().getChannels().stream().map(ImageChannel::getName).toList();
            boolean clock=server.nTimepoints()>1;
            for(int t=1;t<server.nTimepoints();t++)clock&=cal.getTimepoint(t)>cal.getTimepoint(t-1);
            boolean valid=cal.hasPixelSizeMicrons()&&cal.getPixelWidthMicrons()>0&&cal.getPixelHeightMicrons()>0
                    && Double.isFinite(cal.getPixelWidthMicrons()+cal.getPixelHeightMicrons());
            var original=new Profile(channels,server.nZSlices(),server.nTimepoints(),valid,clock,true);
            double pixels=(double)server.getWidth()*server.getHeight();
            biggestPlane=Math.max(biggestPlane,pixels*channels.size()*4);
            inputBytes+=weight*pixels*channels.size()*original.z*original.t*server.getPixelType().getBytesPerPixel();
            var routed=new HashMap<String,Set<Profile>>();
            var names=new HashSet<String>();
            for(var obj:data.getHierarchy().getFlattenedObjectList(null))names.addAll(obj.getMeasurementList().getNames());
            for(var step:steps){
                WorkflowImageSettings.check(stop);
                var inputs=new LinkedHashSet<Profile>();
                if(step.kind().isSource())inputs.add(original);
                for(var link:graph.links())if(link.target().equals(step.id()) && link.port()!=Port.RESULTS)
                    inputs.addAll(routed.getOrDefault(link.source(),Set.of()));
                var outputs=new LinkedHashSet<Profile>();
                for(var profile:inputs) {
                    if(step.bypass()||step.needsSettings()){outputs.add(profile);continue;}
                    try{
                        if(step.kind()==Kind.IMAGE_PREPARATION && "ANNOTATIONS".equals(text(step.settings(),"crop"))){
                            String wanted=text(step.settings(),"annotationClass").strip();
                            boolean exists=data.getHierarchy().getAnnotationObjects().stream().anyMatch(a->a.getROI()!=null &&
                                    a.getROI().isArea() && (wanted.isBlank() || wanted.equals(Objects.toString(a.getPathClass(),""))));
                            boolean dynamic=graph.upstreamIds(step.id()).stream().map(graph::step).anyMatch(s->!s.bypass() &&
                                    (s.kind()==Kind.PIXELS || s.kind()==Kind.CHANNEL_THRESHOLD || s.kind()==Kind.GROOVY || s.kind()==Kind.FILTER_OBJECTS ||
                                     s.kind()==Kind.WATERSHED || s.importsHcsCells() || s.kind()==Kind.SEGMENTATION));
                            if(!exists || !profile.original) findings.add(new Finding(dynamic||exists?"warning":"error",step.id(),
                                    (dynamic||exists?"Verify upstream crop annotations":"No matching area annotations")+
                                    (wanted.isEmpty()?"":" · "+wanted)));
                        }
                        var out=check(step,profile,server,findings,names);
                        outputs.add(out);
                        if(step.kind().producesProjectImages())outputBytes+=weight*pixels*4*out.z*out.t*out.channels.size();
                        if(step.kind()==Kind.EXPORT){
                            var plan=exports.computeIfAbsent(step.id(),k->new ExportPlan());
                            boolean changes=graph.upstreamIds(step.id()).stream().map(graph::step)
                                    .anyMatch(s->s.kind().outputs().contains(Port.OBJECTS)||s.kind().producesProjectImages());
                            double before=plan.pixels+plan.labels+plan.csv;
                            plan.add(step.settings(),out,weight,pixels,data,names,changes);
                            outputBytes+=plan.pixels+plan.labels+plan.csv-before;
                        }
                    }catch(Exception ex){findings.add(new Finding("error",step.id(),reason(ex)));outputs.add(profile);}
                }
                routed.put(step.id(),outputs);
            }
            String details=server.getWidth()+" × "+server.getHeight()+" · "+channels.size()+"C "+original.z+"Z "+original.t+"T · "+
                    (valid?String.format(Locale.ROOT,"%.4g × %.4g µm",cal.getPixelWidthMicrons(),cal.getPixelHeightMicrons()):"No XY calibration")+
                    (original.t>1?(clock?" · timed":" · frames only"):"")+" · "+String.join(", ",channels);
            rows.add(new Input(name,details,findings.stream().distinct().toList()));
        }
    }

    private Profile check(Step step,Profile p,ImageServer<BufferedImage> server,List<Finding> issues,Set<String> names)throws Exception {
        var cfg=step.settings();String id=step.id();
        var channels=p.channels;int z=p.z;boolean xy=p.calibrated,clock=p.timed;int times=p.t;
        switch(step.kind()){
            case IMAGE_CHECK -> {
                if(p.original){
                    for(String result:WorkflowImageCheck.preview(server,cfg,stop))
                        issues.add(new Finding(result.startsWith("STOP")?"error":"warning",id,result));
                }else{
                    var level="STOP".equals(text(cfg,"onFailure"))?"error":"warning";
                    if(cfg.get("channels") instanceof JsonArray required)for(var c:required)
                        if(Collections.frequency(channels,c.getAsString())!=1)
                            issues.add(new Finding(level,id,"Missing or ambiguous channel · "+c.getAsString()));
                    if("true".equals(text(cfg,"calibration"))&&!xy)issues.add(new Finding(level,id,"No valid XY calibration."));
                    if("true".equals(text(cfg,"saturation")))issues.add(new Finding("note",id,"Test this derived image to evaluate saturation."));
                }
            }
            case CALIBRATION -> {
                double x=cfg.get("x").getAsDouble(),y=cfg.get("y").getAsDouble();
                if(!(x>0&&y>0&&Double.isFinite(x+y)))issues.add(new Finding("error",id,"Invalid XY calibration."));
                xy=x>0&&y>0;
                if(cfg.has("frameSeconds"))clock=cfg.get("frameSeconds").getAsDouble()>0;
            }
            case IMAGE_PREPARATION -> {
                if(cfg.get("channels") instanceof JsonArray requested&&!requested.isEmpty()){
                    var selected=new ArrayList<String>();
                    for(var c:requested){
                        if(Collections.frequency(channels,c.getAsString())!=1)issues.add(new Finding("error",id,"Missing or ambiguous channel · "+c.getAsString()));
                        selected.add(c.getAsString());
                    }
                    channels=selected;
                }
                if(!text(cfg,"projection").isBlank()&&!"NONE".equals(text(cfg,"projection")))z=1;
            }
            case DRIFT_CORRECTION -> {
                if(times<2)issues.add(new Finding("error",id,"Drift Correction requires at least two time points."));
                if(z<2 && "XYZ".equals(text(cfg,"mode")))issues.add(new Finding("error",id,"XYZ correction needs at least two Z planes. Move it before projection."));
                if(cfg.has("referenceChannel") && (cfg.get("referenceChannel").getAsInt()<1 ||
                        cfg.get("referenceChannel").getAsInt()>channels.size()))issues.add(new Finding("error",id,"Reference channel is unavailable."));
            }
            case UNMIX, DENOISE -> {
                if(cfg.get("channels") instanceof JsonArray requested)for(var c:requested)
                    if(c.getAsInt()<0 || c.getAsInt()>=channels.size())issues.add(new Finding("error",id,"Unavailable channel "+(c.getAsInt()+1)));
                if(step.kind()==Kind.DENOISE && "true".equals(text(cfg,"maxZ")))z=1;
                if(step.kind()==Kind.UNMIX && "PERCENTILE".equals(text(cfg,"background")))
                    issues.add(new Finding("note",id,"Check that the fit plane contains dark background pixels."));
            }
            case EXTRA_MEASUREMENTS -> {
                if("true".equals(text(cfg,"colocalization"))&&channels.size()<2)
                    issues.add(new Finding("error",id,"Colocalization requires at least two channels."));
                if("true".equals(text(cfg,"spatial"))&&!xy)
                    issues.add(new Finding("error",id,"Spatial measurements require XY calibration."));
            }
            case SEGMENTATION -> {
                if(cfg.get("channels") instanceof JsonObject bands)for(var c:bands.entrySet())if(c.getValue() instanceof JsonObject band){
                    int index=band.get("index").getAsInt();String channel=text(band,"name");
                    // Optional Cellpose inputs use the explicit "None" selector.
                    if(index==-1 && "None".equalsIgnoreCase(channel) && !"primary".equals(c.getKey()))continue;
                    if(!channels.contains(channel)&& (index<0||index>=channels.size()))issues.add(new Finding("error",id,"Missing channel · "+channel));
                    else if(!channel.isBlank()&&!channels.contains(channel))issues.add(new Finding("warning",id,"Check channel mapping · "+channel));
                }
                if(!xy&&cfg.has("expansion")&&cfg.get("expansion").getAsDouble()>0)
                    issues.add(new Finding("error",id,"Cell expansion requires XY calibration."));
            }
            case SPOT_DETECTION, SPOT_TRACKING -> {
                boolean tracking=step.kind()==Kind.SPOT_TRACKING;
                var options=WorkflowSpots.settings(cfg,tracking);
                int n=options.get("frames").getAsInt();
                if(z!=1 || n>p.t || options.get("channel").getAsInt()>channels.size())
                    issues.add(new Finding("error",id,"Check the channel, frame range and single Z plane."));
                if(tracking&&(!xy||options.get("minLength").getAsInt()>(n==0?p.t:n)))
                    issues.add(new Finding("error",id,"Check XY calibration and minimum observations."));
            }
            case CHANNEL_THRESHOLD -> {
                if(p.t>1 || z>1)issues.add(new Finding("error",id,"Single Channel Threshold requires one Z and T plane."));
                if(Collections.frequency(channels,text(cfg,"channel"))!=1)
                    issues.add(new Finding("error",id,"Missing or ambiguous threshold channel · "+text(cfg,"channel")));
            }
            case WATERSHED -> {
                if(p.t>1||z>1)issues.add(new Finding("warning",id,"Watershed processes only the first Z and T plane."));
            }
            case TRACKASTRA -> {
                if(z!=1||p.t<2||!xy)issues.add(new Finding("error",id,"Tracking requires calibrated XY, one Z plane and multiple frames."));
                if(cfg.get("channel").getAsInt()>channels.size())issues.add(new Finding("error",id,"Tracking channel is missing."));
                if(!clock)issues.add(new Finding("warning",id,"No validated time axis. Speed is per frame."));
            }
            case FILTER_OBJECTS -> {
                var field=text(cfg,"measurement");
                if(DataConnections.needsMeasurement(step) && !field.isBlank() && (!p.original || !names.contains(field)))
                    issues.add(new Finding("note",id,"Confirm this measurement after upstream processing · "+field));
            }
            case INTERACTIVE_ANALYSIS -> {
                if(cfg.get("plots") instanceof JsonArray plots)for(var item:plots){
                    var plot=item.getAsJsonObject();
                    if("SPATIAL".equals(text(plot,"plot")) && (plot.get("z").getAsInt()>z || plot.get("t").getAsInt()>p.t))
                        issues.add(new Finding("error",id,"The map plane is outside the image."));
                    if(!"COUNT".equals(text(plot,"summary")) || !Set.of("BAR","TIME").contains(text(plot,"plot")))
                        for(String key:List.of("x","y")) {
                            String field=text(plot,key);
                            if(!field.isBlank()&&!names.contains(field))issues.add(new Finding("note",id,"Check after upstream steps · "+field));
                        }
                }
            }
            case CONFLUENCE -> {
                var channel=text(cfg,"channel");
                if(!channel.isEmpty()&&!channels.contains(channel))issues.add(new Finding("warning",id,"Check channel · "+channel));
            }
            case DECONVOLVE -> {
                int start=cfg.has("timeStart")?cfg.get("timeStart").getAsInt():1;
                int end=cfg.has("timeStop")?cfg.get("timeStop").getAsInt():0;
                int stride=cfg.has("timeStep")?cfg.get("timeStep").getAsInt():1;
                if(end==0)end=times;
                if(start<1 || start>times || end<start || stride<1)issues.add(new Finding("error",id,"Check the deconvolution time range."));
                else times=1+(Math.min(end,times)-start)/stride;
                if(!xy&&!cfg.has("pixelSizeXy"))issues.add(new Finding("warning",id,"Set XY spacing for the PSF."));
                if(z>1&&!server.getPixelCalibration().hasZSpacingMicrons()&&!cfg.has("pixelSizeZ"))issues.add(new Finding("warning",id,"Verify Z spacing for the PSF."));
            }
            default -> {}
        }
        return new Profile(channels,z,times,xy,clock,p.original&&!step.kind().producesProjectImages()&&step.kind()!=Kind.CALIBRATION);
    }
}