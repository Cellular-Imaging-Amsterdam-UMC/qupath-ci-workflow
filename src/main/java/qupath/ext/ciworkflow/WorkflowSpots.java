package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.stage.Window;
import qupath.lib.geom.Point2;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.*;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.projects.*;
import qupath.lib.regions.*;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.*;

public final class WorkflowSpots {
    static final String OWNER="CI Spot set", TYPE="CI Spot type", ID="Tracking: Track ID";
    static final String SIGNAL="Track: signal", SNR="Track: local SNR", WIDTH="Track: FWHM um";
    static final String[] LINK_FIELDS={ID,SIGNAL,SNR,WIDTH};
    static final Gson JSON=new Gson();

    public static final class Detection {
        public static void validateRunSettings(JsonObject cfg){settings(cfg,false);}
        public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject cfg){
            return SpotDialog.show(owner,sample,cfg,false);
        }
        public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
                List<ProjectImageEntry<BufferedImage>> images, JsonObject cfg, Path folder, BooleanSupplier cancel,
                BiConsumer<Double,String> progress)throws Exception{
            return execute(gui,project,images,cfg,folder,cancel,progress,false);
        }
    }
    public static final class Tracking {
        public static void validateRunSettings(JsonObject cfg){settings(cfg,true);}
        public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject cfg){
            return SpotDialog.show(owner,sample,cfg,true);
        }
        public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
                List<ProjectImageEntry<BufferedImage>> images, JsonObject cfg, Path folder, BooleanSupplier cancel,
                BiConsumer<Double,String> progress)throws Exception{
            return execute(gui,project,images,cfg,folder,cancel,progress,true);
        }
    }

    record Field(String key,String label,double initial,double low,double high,boolean integer){}
    static List<Field> fields(boolean tracking){
        var fields=new ArrayList<>(List.of(new Field("channel","Channel (1-based)",1,1,65535,true),
                new Field("frames","First N frames (0 = all)",0,0,1000000,true),
                new Field("previewFrame","Preview frame (0 = middle)",0,0,1000000,true)));
        fields.addAll(tracking?List.of(new Field("minLength","Minimum observations",10,2,1000000,true),
                new Field("minRadius","Minimum gate (px)",6,.1,10000,false),
                new Field("maxRadius","Maximum step (px)",10,.1,10000,false),
                new Field("gap","Maximum missed frames",1,0,10,true),
                new Field("maxWidth","FWHM cutoff (µm)",.5,.001,10000,false),
                new Field("coverage","Minimum coverage (0–1)",.8,0,1,false),
                new Field("trail","Trail history (frames)",10,0,500,true)):
                List.of(new Field("threshold","Peak threshold (SD)",4,0,100,false),
                        new Field("snr","Minimum local SNR",1.15,0,10000,false),
                        new Field("support","Core pixels above background",9,1,13,true)));
        return fields;
    }

    static JsonObject settings(JsonObject cfg, boolean tracking){
        var result=new JsonObject();
        for(String key:List.of("prefix","framePrefix")){
            if(cfg.has(key)&&(!(cfg.get(key) instanceof JsonPrimitive p)||!p.isString()))
                throw new IllegalArgumentException(key+" must be text.");
            String s=cfg.has(key)?cfg.get(key).getAsString().strip():key.equals("prefix")?"CI":"";
            if(s.length()>64 || s.contains(":") || s.chars().anyMatch(Character::isISOControl) || key.equals("prefix")&&s.isBlank())
                throw new IllegalArgumentException("Invalid "+key+". Use up to 64 characters without colons.");
            result.addProperty(key,s);
        }
        for(var f:fields(tracking)){
            double value=cfg.has(f.key()) && cfg.get(f.key()) instanceof JsonPrimitive p && p.isNumber()
                    ?p.getAsDouble():cfg.has(f.key())?Double.NaN:f.initial();
            if(!Double.isFinite(value)||value<f.low()||value>f.high()||f.integer()&&value!=Math.rint(value))
                throw new IllegalArgumentException(f.label()+" must be "+(f.integer()?"an integer ":"")+"between "+f.low()+" and "+f.high()+".");
            if(f.integer())result.addProperty(f.key(),(int)value);
            else result.addProperty(f.key(),value);
        }
        if(tracking&&result.get("minRadius").getAsDouble()>result.get("maxRadius").getAsDouble())
            throw new IllegalArgumentException("Minimum gate exceeds maximum step.");
        if(result.get("frames").getAsInt()>0 && result.get("previewFrame").getAsInt()>result.get("frames").getAsInt())
            throw new IllegalArgumentException("Preview frame is outside the processed range.");
        result.addProperty("tracking",tracking);
        return result;
    }

    static int count(ImageServer<?> server,JsonObject settings){
        int n=settings.get("frames").getAsInt();
        if(n==0)n=server.nTimepoints();
        if(n>server.nTimepoints()||settings.get("channel").getAsInt()>server.nChannels()||server.nZSlices()!=1)
            throw new IllegalArgumentException("Choose an available channel and frame range from a single Z plane.");
        if(server.getWidth()<11||server.getHeight()<11||(long)server.getWidth()*server.getHeight()>16777216)
            throw new IllegalArgumentException("Spot planes must be at least 11 × 11 and at most 16 megapixels.");
        if(settings.get("tracking").getAsBoolean()){
            var c=server.getPixelCalibration();
            if(!c.hasPixelSizeMicrons() || Math.abs(c.getPixelWidthMicrons()-c.getPixelHeightMicrons())>1e-5)
                throw new IllegalArgumentException("Spot Tracking requires square pixels calibrated in µm.");
            if(n<settings.get("minLength").getAsInt())throw new IllegalArgumentException("Minimum observations exceed the available frames.");
        }
        if(settings.get("previewFrame").getAsInt()>n)throw new IllegalArgumentException("Preview frame exceeds the movie length.");
        return n;
    }

    static String prefix(JsonObject cfg){return cfg.has("prefix")?cfg.get("prefix").getAsString().strip():"CI";}
    static boolean owned(PathObject o,String prefix){return o.isDetection()&&prefix.equals(o.getMetadata().get(OWNER));}
    static boolean trail(PathObject o){return "trail".equals(o.getMetadata().get(TYPE));}
    static PathClass candidate(String prefix){return PathClass.fromString(prefix+" spot",0x37D7FD);}
    record Position(int t,int x,int y){}
    record Summary(String image,int frames,int candidates,int linked,int tracks,int trails){}

    private static List<ProjectImageEntry<BufferedImage>> execute(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> images, JsonObject cfg, Path folder, BooleanSupplier cancel,
            BiConsumer<Double,String> progress,boolean tracking)throws Exception{
        var options=settings(cfg,tracking);
        var label=tracking?"Spot Tracking":"Spot Detection";
        if(gui!=null)WorkflowImageObjects.applyOnFx(()->WorkflowImageObjects.requireSaved(gui,project,images,label));
        var report=new ArrayList<Summary>();
        for(int i=0;i<images.size();i++){
            WorkflowImageSettings.check(cancel);
            var entry=images.get(i);
            var data=entry.readImageData();
            int index=i;
            try(var server=data.getServer()){
                var result=process(data,options,folder.getFileName().toString(),entry.getImageName(),cancel,
                        f->progress.accept((index+f)/images.size(),label+" · "+(index+1)+" / "+images.size()+" · "+entry.getImageName()));
                SpotMovie.save(folder,entry.getID(),data.getHierarchy().getDetectionObjects(),prefix(options),tracking);
                WorkflowImageObjects.saveObjects(gui,project,entry,data,label,cancel);
                report.add(result);
                Files.writeString(folder.resolve("spots.json"),JSON.toJson(report));
            }catch(IOException|IllegalArgumentException ex){throw new IOException(entry.getImageName()+" · "+ex.getMessage(),ex);}
        }
        return images;
    }

    static Summary process(ImageData<BufferedImage> data,JsonObject options,String step,String name,
                           BooleanSupplier cancel,DoubleConsumer progress)throws Exception{
        var cfg=options.deepCopy();
        var server=data.getServer();
        var hierarchy=data.getHierarchy();
        int n=count(server,cfg);
        boolean tracking=cfg.get("tracking").getAsBoolean();
        String prefix=prefix(cfg), frameTag=cfg.get("framePrefix").getAsString();
        cfg.addProperty("width",server.getWidth());
        cfg.addProperty("height",server.getHeight());
        cfg.addProperty("count",n);
        if(tracking)cfg.addProperty("pixelSize",server.getPixelCalibration().getPixelWidthMicrons());
        var frames=new TreeMap<Integer,PathObject>();
        if(!frameTag.isBlank()){
            for(var a:hierarchy.getAnnotationObjects()){
                if(!frameTag.equals(a.getMetadata().get("CI Measure Frames")))continue;
                int t=a.getROI().getT();
                if(t<n && frames.put(t,a)!=null)throw new IllegalArgumentException("Choose a single whole-image Measure Frames series.");
            }
            if(frames.size()!=n)throw new IllegalArgumentException("Run Measure Frames with prefix "+frameTag+" before this step.");
        }
        var previous=hierarchy.getDetectionObjects().stream().filter(o->owned(o,prefix)).toList();
        var remove=tracking?previous.stream().filter(WorkflowSpots::trail).toList():previous;
        var add=new ArrayList<PathObject>();
        var candidates=new HashMap<Position,PathObject>();
        var history=new HashMap<Integer,TreeMap<Integer,Point2>>();
        var scratch=Files.createTempDirectory("ci-spots-");
        int linkedCount=0;
        try{
            if(tracking){
                try(var out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(scratch.resolve("xy.bin"))))){
                    for(var spot:previous){
                        if(trail(spot))continue;
                        var roi=spot.getROI();
                        int t=roi.getT(),x=(int)roi.getCentroidX(),y=(int)roi.getCentroidY();
                        if(t<0||t>=n||x<5||y<5||x>=server.getWidth()-5||y>=server.getHeight()-5
                                ||spot.getMeasurementList().get("Spot: channel")!=cfg.get("channel").getAsInt()
                                ||spot.getMeasurementList().get("Spot: frames")!=n)
                            throw new IllegalArgumentException("Spot set, channel or frame range does not match Spot Detection.");
                        candidates.put(new Position(t,x,y),spot);
                        out.writeInt(t);out.writeInt(y);out.writeInt(x);
                    }
                }
                if(candidates.isEmpty()&&frames.values().stream().anyMatch(a->a.getMeasurementList().get(prefix+" spot count")!=0))
                    throw new IllegalArgumentException("Inconsistent spot counts. Run Spot Detection again.");
            }
            worker(server,cfg,scratch,cancel,progress);
            WorkflowImageSettings.check(cancel);
            if(!tracking){
                int[] counts=new int[n];
                try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(scratch.resolve("spots.bin"))))){
                    while(in.available()>0){
                        int t=(int)in.readFloat();
                        double x=in.readFloat()+.5,y=in.readFloat()+.5;
                        var spot=PathObjects.createDetectionObject(ROIs.createEllipseROI(x-2.5,y-2.5,5,5,ImagePlane.getPlane(0,t)),candidate(prefix));
                        tag(spot,prefix,step,"spot");
                        try(var m=spot.getMeasurementList()){
                            m.put("Spot: signal",in.readFloat());
                            m.put("Spot: local SNR",in.readFloat());
                            m.put("Spot: channel",cfg.get("channel").getAsInt());
                            m.put("Spot: frames",n);
                        }
                        counts[t]++;
                        add.add(spot);
                    }
                }
                frames.forEach((t,a)->{
                    try(var m=a.getMeasurementList()){
                        m.put(prefix+" spot count",counts[t]);
                        m.remove(prefix+" linked count");
                    }
                    a.getMetadata().remove(prefix+" observations");
                });
            }else{
                var good=PathClass.fromString(prefix+" spot linked",0x60F7AA);
                var bad=PathClass.fromString(prefix+" spot flagged",0xEC95DD);
                var line=PathClass.fromString(prefix+" trail",0xFFB63F);
                for(var spot:candidates.values()){
                    spot.setPathClass(candidate(prefix));
                    try(var m=spot.getMeasurementList()){m.removeAll(LINK_FIELDS);}
                }
                try(var rows=Files.newBufferedReader(scratch.resolve("tracks.jsonl"))){
                    for(int t=0;t<n;t++){
                        WorkflowImageSettings.check(cancel);
                        var row=rows.readLine();
                        var points=JsonParser.parseString(row).getAsJsonArray();
                        var a=frames.get(t);
                        if(a!=null){
                            a.getMetadata().put(prefix+" observations",row);
                            try(var m=a.getMeasurementList()){m.put(prefix+" linked count",points.size());}
                        }
                        for(var point:points){
                            var p=point.getAsJsonArray();
                            int id=p.get(0).getAsInt(),x=p.get(1).getAsInt(),y=p.get(2).getAsInt();
                            var spot=candidates.remove(new Position(t,x,y));
                            if(spot==null)throw new IOException("Missing or repeated spot.");
                            spot.setPathClass(p.get(6).getAsBoolean()?good:bad);
                            try(var m=spot.getMeasurementList()){
                                m.put(ID,id);m.put(SIGNAL,p.get(3).getAsDouble());m.put(SNR,p.get(4).getAsDouble());
                                if(!p.get(5).isJsonNull())m.put(WIDTH,p.get(5).getAsDouble());
                            }
                            linkedCount++;
                            var path=history.computeIfAbsent(id,k->new TreeMap<>());
                            path.put(t,new Point2(x+.5,y+.5));
                            path.headMap(t-cfg.get("trail").getAsInt()).clear();
                            if(path.values().stream().allMatch(path.firstEntry().getValue()::equals))continue;
                            var roi=ROIs.createPolylineROI(new ArrayList<>(path.values()),ImagePlane.getPlane(0,t));
                            var tail=PathObjects.createDetectionObject(roi,line);
                            tag(tail,prefix,step,"trail");
                            try(var m=tail.getMeasurementList()){m.put(ID,id);}
                            add.add(tail);
                        }
                    }
                }
            }
            if(!remove.isEmpty())hierarchy.removeObjects(remove,true);
            if(!add.isEmpty())hierarchy.addObjects(add);
            hierarchy.fireHierarchyChangedEvent(WorkflowSpots.class);
            return new Summary(name,n,tracking?candidates.size()+linkedCount:add.size(),linkedCount,history.size(),tracking?add.size():0);
        }finally{
            try(var files=Files.list(scratch)){for(var file:files.toList())Files.deleteIfExists(file);}
            Files.deleteIfExists(scratch);
        }
    }

    private static void tag(PathObject spot,String prefix,String step,String type){
        spot.getMetadata().put(OWNER,prefix);
        spot.getMetadata().put(TYPE,type);
        spot.getMetadata().put("CI Workflow step",step);
    }

    private static void worker(ImageServer<BufferedImage> server,JsonObject cfg,Path dir,BooleanSupplier cancel,
                               DoubleConsumer progress)throws Exception{
        try(var in=WorkflowSpots.class.getResourceAsStream("spots.py")){Files.copy(Objects.requireNonNull(in),dir.resolve("spots.py"));}
        Files.writeString(dir.resolve("settings.json"),JSON.toJson(cfg));
        String python=System.getenv("QUPATH_FULL_PYTHON");
        if(python==null||python.isBlank())python=System.getProperty("os.name").startsWith("Windows")?"python":"python3";
        var log=dir.resolve("worker.log");
        var builder=new ProcessBuilder(python,"-I",dir.resolve("spots.py").toString(),dir.toString());
        builder.environment().put("OPENBLAS_NUM_THREADS","1");
        var child=builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        // The worker may still be linking the previous frame when a pipe write blocks.
        var watcher=Thread.ofVirtual().start(()->{
            try{
                while(!child.waitFor(250,TimeUnit.MILLISECONDS)){
                    if(cancel.getAsBoolean()){child.destroyForcibly();break;}
                }
            }catch(InterruptedException ignored){Thread.currentThread().interrupt();}
        });
        try{
            int w=server.getWidth(),h=server.getHeight(),n=cfg.get("count").getAsInt();
            int band=cfg.get("channel").getAsInt()-1;
            var bytes=ByteBuffer.allocate(w*h*4).order(ByteOrder.LITTLE_ENDIAN);
            var values=new float[w*h];
            try(var out=child.getOutputStream()){
                for(int t=0;t<n;t++){
                    WorkflowImageSettings.check(cancel);
                    var req=RegionRequest.createInstance(server.getPath(),1,0,0,w,h,0,t+(cfg.has("offset")?cfg.get("offset").getAsInt():0));
                    server.readRegion(req).getRaster().getSamples(0,0,w,h,band,values);
                    bytes.asFloatBuffer().put(values);
                    out.write(bytes.array());
                    if(t%10==0)progress.accept(.9*(t+1)/n);
                }
            }
            while(!child.waitFor(200,TimeUnit.MILLISECONDS))WorkflowImageSettings.check(cancel);
            if(child.exitValue()!=0)throw new IOException("Spot worker failed.");
        }catch(IOException e){
            WorkflowImageSettings.check(cancel);
            var error=Files.readString(log,java.nio.charset.StandardCharsets.ISO_8859_1).strip();
            if(error.isBlank())throw e;
            throw new IOException(error.substring(Math.max(0,error.length()-1000)),e);
        }finally{
            watcher.interrupt();
            if(child.isAlive())child.destroyForcibly().waitFor();
        }
    }
    private WorkflowSpots(){}
}
