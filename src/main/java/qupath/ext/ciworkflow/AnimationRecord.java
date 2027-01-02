package qupath.ext.ciworkflow;

import com.google.gson.Gson;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.geom.PathIterator;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static qupath.ext.ciworkflow.Workflow.*;

/** Keep the routing and the geometry as seen at each step. Pixels stay in the
 * source or run folder. No network reads, bitmap copies or extra project entries. */
final class AnimationRecord {
    static final String FILE="animation.zip";
    static final Gson GSON=new Gson();
    record Ref(String origin,String id,String name,String file,String overlay){}
    record Design(String condition,String biological,String technical){
        static Design forEntry(ProjectImageEntry<?> entry) {
            var meta=entry.getMetadata();
            return new Design(ImageGroups.name(entry),meta.getOrDefault("Biological replicate",""),
                    meta.getOrDefault("Technical replicate",meta.getOrDefault("HCS well","")));
        }
    }
    record Index(int version,Map<String,List<Ref>> steps,Map<String,String> states,Map<String,Design> design){}
    private final Map<String,Design> design=new LinkedHashMap<>();
    record Mark(int t,int z,double x,double y,String path,String color){}
    record Layer(int count,List<Mark> marks,Map<String,Integer> classes,Map<String,Double> means,Map<String,Integer> samples){}
    private final Map<String,List<Ref>> steps=new LinkedHashMap<>();
    private final Map<String,String> origin=new HashMap<>();
    private final Map<String,String> files=new HashMap<>();
    private Path root,temp;
    private ZipOutputStream zip;
    private AnimationLayers.Writer layers;
    private int number;
    private static void warn(Exception e){
        org.slf4j.LoggerFactory.getLogger(AnimationRecord.class).warn("Animation snapshot unavailable",e);
    }
    void start(Path folder){
        try {
            root=folder.toAbsolutePath().normalize();
            temp=Files.createTempFile(root,".animation-",".tmp");
            zip=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)));
            zip.setLevel(Deflater.DEFAULT_COMPRESSION);
            layers=new AnimationLayers.Writer(root);
        } catch(Exception e){warn(e);}
    }

    static boolean hasLayer(Step s){
        return switch(s.kind()){
            case SPOT_DETECTION, SPOT_TRACKING, CHANNEL_THRESHOLD, PIXELS, WATERSHED, SEGMENTATION, FILTER_OBJECTS, OBJECT_CLASSIFIER,
                 MEASURE_FRAMES, MEASURE_OBJECTS, EXTRA_MEASUREMENTS, GROOVY -> true;
            default -> false;
        };
    }

    static Layer layer(ProjectImageEntry<BufferedImage> entry,Step step) throws IOException {
        return layer(entry,step,false);
    }

    private static Layer layer(ProjectImageEntry<BufferedImage> entry,Step step,boolean countsOnly) throws IOException {
        var hierarchy=entry.readHierarchy();
        RunStats.hierarchyObserved();
        var classes=new TreeMap<String,Integer>();
        var stats=new LinkedHashMap<String,DoubleSummaryStatistics>();
        if (step.kind() == Kind.EXTRA_MEASUREMENTS && !step.bypass() && !countsOnly) {
            var options = WorkflowExtraMeasurements.settings(step.settings());
            if (options.distance()) {
                String unit = entry.getServerBuilder().getMetadata()
                        .map(meta -> meta.getPixelCalibration().hasPixelSizeMicrons()).orElse(false) ? " (µm)" : " (px)";
                options.distances().stream().limit(12).forEach(rule ->
                        stats.put(rule.measurementName()+unit, new DoubleSummaryStatistics()));
            }
        }
        List<Mark> marks=new ArrayList<>();
        int count=0, budget=1_200_000;
        boolean dense=hierarchy.nObjects()>5000;
        // Spread the display budget over the entire series, including its final frames.
        int stride=Math.max(1,Math.ceilDiv(hierarchy.nObjects(),40000));
        for(var obj:hierarchy.getFlattenedObjectList(null)){
            var roi=obj.getROI();
            if(roi==null||roi.isEmpty())continue;
            RunStats.observe(obj);
            if((step.kind()==Kind.SEGMENTATION || step.kind()==Kind.CHANNEL_THRESHOLD) && !step.id().equals(obj.getMetadata().get("CI Workflow step")))continue;
            if(step.kind()==Kind.PIXELS && obj.isDetection()!=(step.settings().has("detections")
                    && step.settings().get("detections").getAsBoolean()))continue;
            if((step.kind()==Kind.WATERSHED||step.kind()==Kind.OBJECT_CLASSIFIER) && !obj.isDetection())continue;
            if(step.kind()==Kind.FILTER_OBJECTS && step.settings().has("objectType")){
                String type=step.settings().get("objectType").getAsString();
                if(type.equals("DETECTIONS")&&!obj.isDetection() || type.equals("ANNOTATIONS")&&!obj.isAnnotation())continue;
            }
            if(step.kind()==Kind.SPOT_DETECTION || step.kind()==Kind.SPOT_TRACKING){
                if(!WorkflowSpots.owned(obj,WorkflowSpots.prefix(step.settings())) || WorkflowSpots.trail(obj))continue;
                if(step.kind()==Kind.SPOT_TRACKING&&!obj.getMeasurementList().containsKey(WorkflowSpots.ID))continue;
            }
            RunStats.count(obj);
            if(countsOnly)continue;
            var type=obj.getPathClass();
            String label=type==null?(obj.isDetection()?"Detection":"Annotation"):type.toString();
            classes.merge(label,1,Integer::sum);
            var list=obj.getMeasurementList();
            if((count<50 || step.kind()==Kind.EXTRA_MEASUREMENTS && stats.size()<2) && stats.size()<12)for(var key:list.getNames()){
                if(stats.size()>=12)break;
                if(step.kind()==Kind.EXTRA_MEASUREMENTS && !key.startsWith("Extra") && !key.endsWith(": Count") && !key.endsWith(": Positive"))continue;
                if(!key.contains("ID") && !key.contains("Index"))stats.computeIfAbsent(key,k->new DoubleSummaryStatistics());
            }
            for(var stat:stats.entrySet()){
                double value=list.get(stat.getKey());
                if(Double.isFinite(value))stat.getValue().accept(value);
            }
            count++;
            if((count-1)%stride!=0||!Double.isFinite(roi.getCentroidX()+roi.getCentroidY()))continue;
            String shape="";
            if(!dense && budget>0 && roi.isArea()){
                var outline=roi.getShape();
                if(roi.getNumPoints()>65 && step.kind()!=Kind.PIXELS){
                    try{
                        outline=qupath.lib.roi.ShapeSimplifier.simplifyPath(new java.awt.geom.Path2D.Double(outline),1.0);
                    }catch(RuntimeException ignored){ /* Retain the original path. */ }
                }
                var it=outline.getPathIterator(null,.6);
                double[] xy=new double[6];
                var path=new StringBuilder();
                while(!it.isDone() && path.length()<(step.kind()==Kind.PIXELS?400000:6000)){
                    int cmd=it.currentSegment(xy);
                    if(cmd==PathIterator.SEG_CLOSE)path.append('Z');
                    else path.append(cmd==PathIterator.SEG_MOVETO?'M':'L').append(Math.round(xy[0]*10)).append(' ').append(Math.round(xy[1]*10));
                    it.next();
                }
                if(it.isDone())shape=path.toString();
                budget-=shape.length();
            }
            String color=type==null||type.getColor()==null?"#63ffd0":"#"+Integer.toHexString((type.getColor()&0xffffff)|0x1000000).substring(1);
            if(step.kind()==Kind.EXTRA_MEASUREMENTS && step.settings().has("assignment")){
                if(label.toLowerCase(Locale.ROOT).endsWith(" positive"))color="#ffbd62";
                else if(label.toLowerCase(Locale.ROOT).endsWith(" negative"))color="#68c6e0";
            }
            marks.add(new Mark(roi.getT(),roi.getZ(),Math.round(roi.getCentroidX()*10)/10.,Math.round(roi.getCentroidY()*10)/10.,shape,color));
        }
        // Avoid drawing detailed outlines only in the first tiles of a large field.
        if(budget<=0)marks.replaceAll(m->new Mark(m.t,m.z,m.x,m.y,"",m.color));
        var means=new LinkedHashMap<String,Double>();
        stats.forEach((name,stat)->{if(Double.isFinite(stat.getAverage()))means.put(name,stat.getAverage());});
        var samples=new LinkedHashMap<String,Integer>();
        stats.forEach((name,stat)->samples.put(name,(int)stat.getCount()));
        return new Layer(count,marks,classes,means,samples);
    }

    private String relative(ProjectImageEntry<BufferedImage> e){
        try{
            for(var uri:e.getURIs()) if("file".equalsIgnoreCase(uri.getScheme())){
                var file=Path.of(uri).toAbsolutePath().normalize();
                if(file.startsWith(root))return root.relativize(file).toString().replace('\\','/');
            }
        }catch(Exception ignored){}
        return "";
    }

    private static void countLinkedObjects(Step step,ProjectImageEntry<BufferedImage> entry)throws IOException{
        if((step.kind()==Kind.TRACKASTRA || step.importsHcsCells() || step.kind()==Kind.INPUT) && entry.hasImageData()){
            var hierarchy=entry.readHierarchy();
            RunStats.hierarchyObserved();
            for(var obj:hierarchy.getFlattenedObjectList(null)) {
                if(obj.hasROI() && !obj.getROI().isEmpty()) RunStats.observe(obj);
                if(step.importsHcsCells() || step.kind()==Kind.TRACKASTRA && obj.isDetection()
                        && obj.getMeasurementList().containsKey("Tracking: Track ID")) RunStats.count(obj);
            }
        }
    }

    /** BIOMERO without replay still needs the same object and column counts in the run summary. */
    static void countsOnly(Step step,Collection<ProjectImageEntry<BufferedImage>> outputs){
        if(step.bypass())return;
        for(var entry:outputs)try{
            countLinkedObjects(step,entry);
            if(hasLayer(step) && entry.hasImageData())layer(entry,step,true);
        }catch(Exception e){warn(e);}
    }

    static int parentIndex(Step step,String file,int i,int inputs,int outputs){
        int parent=inputs==1?0:inputs==outputs?i:-1;
        if(step.kind()==Kind.IMAGE_PREPARATION && !file.isBlank()){
            var name=Path.of(file).getFileName().toString();
            if(name.matches("[0-9]+-[0-9]+-prepared\\.ome\\.zarr"))parent=Integer.parseInt(name.split("-")[0])-1;
        }
        return parent;
    }

    void capture(Step step,Collection<ProjectImageEntry<BufferedImage>> inputs,List<ProjectImageEntry<BufferedImage>> outputs){
        if(zip==null)return;
        try{
            var refs=new ArrayList<Ref>();
            var parents=List.copyOf(inputs);
            var images=outputs.isEmpty() && !step.kind().producesProjectImages()?parents:outputs;
            int i=0;
            for(var entry:images){
                String id=entry.getID();
                String file=files.getOrDefault(id,"");
                if(step.kind().isSource()){
                    origin.put(id,id);
                    if(step.kind()==Kind.INPUT)design.put(id,Design.forEntry(entry));
                }
                else if(step.kind().producesProjectImages()&&!step.bypass()){
                    file=relative(entry);
                    files.put(id,file);
                    int parent=parentIndex(step,file,i,parents.size(),images.size());
                    if(parent>=0&&parent<parents.size())origin.put(id,origin.getOrDefault(parents.get(parent).getID(),parents.get(parent).getID()));
                }
                String layer="";
                if(!step.bypass())countLinkedObjects(step,entry);
                if(!step.bypass() && hasLayer(step)){
                    try{
                        var snapshot=entry.hasImageData()?layer(entry,step):
                                new Layer(0,List.of(),Map.of(),Map.of(),Map.of());
                        int n=++number;
                        var key=AnimationLayers.key(n);
                        put(key,layers.encode(id,n,snapshot));
                        layer=key;
                    }catch(Exception e){warn(e);}
                    if(step.kind()==Kind.MEASURE_FRAMES && entry.hasImageData()){
                        try{
                            var series=AnimationInsights.measurements(entry,step);
                            var payload=GSON.toJson(series).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            if(!series.isEmpty()&&payload.length<2_000_000)
                                put("frames/"+step.id()+"/"+id+".json",payload);
                        }catch(Exception e){warn(e);}
                    }
                }
                refs.add(new Ref(origin.getOrDefault(id,id),id,entry.getImageName(),file,layer));
                i++;
            }
            steps.put(step.id(),refs);
        }catch(Exception e){warn(e);}
    }

    private void put(String key,byte[] bytes)throws IOException{
        zip.putNextEntry(new ZipEntry(key));
        zip.write(bytes);
        zip.closeEntry();
    }
    void finish(Map<String,WorkflowRun.Progress> states,boolean success){
        if(temp==null)return;
        try{
            try(var out=zip){
                if(!success || out==null)return;
                Map<String,String> status=new LinkedHashMap<>();
                states.forEach((key,p)->status.put(key,p.state()));
                put("index.json",GSON.toJson(new Index(2,steps,status,design)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            Files.move(temp,root.resolve(FILE));
        }catch(Exception e){warn(e);}
        finally{
            try{if(layers!=null)layers.close();}catch(IOException e){warn(e);}
            try{Files.deleteIfExists(temp);}catch(IOException e){warn(e);}
        }
    }
}
