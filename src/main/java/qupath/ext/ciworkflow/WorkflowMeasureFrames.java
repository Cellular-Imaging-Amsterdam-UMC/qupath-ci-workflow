package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.ImagePlane;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.ROIs;
import qupath.lib.roi.interfaces.ROI;

import java.awt.Shape;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

/** Full resolution time-series measurements. One output annotation per region and frame. */
public final class WorkflowMeasureFrames {
    private static final String TAG = "CI Measure Frames";
    private static final String CLASS = "Frame measurements";
    private static final int TILE = 512;

    enum ZMode {
        ALL("All Z slices · count each voxel once"),
        FIRST("First Z slice only"),
        MAX("Maximum-intensity projection");
        final String label;
        ZMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    record Settings(List<Double> thresholds, List<String> names, String timeUnit, List<Double> times,
                    String prefix, ZMode zMode, boolean useAnnotations, String annotationClass) {
        Settings {
            if (prefix.isBlank()) throw new IllegalArgumentException("Enter a name for the series.");
            if (!List.of("s","min","h").contains(timeUnit))
                throw new IllegalArgumentException("Choose seconds, minutes or hours.");
            if (names.stream().anyMatch(String::isBlank) || names.stream().distinct().count()!=names.size())
                throw new IllegalArgumentException("Each channel label must be unique and non-empty.");
            if (!names.isEmpty() && thresholds.size()>1 && thresholds.size()!=names.size())
                throw new IllegalArgumentException("Use one shared threshold or one per channel.");
            for (int i=1;i<times.size();i++) if (times.get(i)<=times.get(i-1))
                throw new IllegalArgumentException("Frame times must be strictly increasing.");
        }
        void checkImage(ImageServer<?> server) {
            int nc=server.nChannels();
            if ((!names.isEmpty() && names.size()!=nc) || (thresholds.size()>1 && thresholds.size()!=nc))
                throw new IllegalArgumentException("This image has "+nc+" channels. Check the labels and thresholds.");
            if (!times.isEmpty() && times.size()!=server.nTimepoints())
                throw new IllegalArgumentException("Enter one time per frame ("+server.nTimepoints()+") or leave the list empty.");
        }
        double threshold(int c) {
            return thresholds.isEmpty() ? 0 : thresholds.get(thresholds.size()==1 ? 0 : c);
        }
        double[] clock(ImageServer<?> server) {
            if (!times.isEmpty()) return times.stream().mapToDouble(Double::doubleValue).toArray();
            var cal=server.getPixelCalibration();
            if (cal.nTimepoints()!=server.nTimepoints() || cal.getTimeUnit()==null) return new double[0];
            double scale=cal.getTimeUnit().toNanos(1)/1e9 / switch(timeUnit) {
                case "min" -> 60;
                case "h" -> 3600;
                default -> 1;
            };
            var result=new double[server.nTimepoints()];
            for(int t=0;t<result.length;t++){
                result[t]=(cal.getTimepoint(t)-cal.getTimepoint(0))*scale;
                if(!Double.isFinite(result[t]) || t>0 && result[t]<=result[t-1]) return new double[0];
            }
            return result;
        }
    }

    static Settings settings(JsonObject json) {
        var labels=names(json,"names");
        if(json.has("names") && labels.size()!=json.getAsJsonArray("names").size())
            throw new IllegalArgumentException("Each channel label must be unique.");
        return new Settings(numbers(json,"thresholds"),labels,text(json,"timeUnit","min"),numbers(json,"times"),
                text(json,"prefix","Frames"),choice(json,"zMode",ZMode.ALL),
                flag(json,"useAnnotations",false),text(json,"annotationClass",""));
    }

    public static void validate(JsonObject config) { settings(config); }
    public static void validateRunSettings(JsonObject config) { validate(config); }

    private static List<Double> numbers(JsonObject config,String key) {
        var values=new ArrayList<Double>();
        if(!config.has(key)) return List.of();
        if(!config.get(key).isJsonArray()) throw new IllegalArgumentException(key+" must be an array.");
        for (var x:config.getAsJsonArray(key)){
            if(!x.isJsonPrimitive() || !x.getAsJsonPrimitive().isNumber() || !Double.isFinite(x.getAsDouble()))
                throw new IllegalArgumentException(key+" must contain only finite numbers.");
            values.add(x.getAsDouble());
        }
        return List.copyOf(values);
    }

    private static List<String> channelLabels(ImageServer<?> server) {
        var channels=server.getMetadata().getChannels();
        var result=new ArrayList<String>();
        for(int i=0;i<channels.size();i++){
            String label=channels.get(i).getName().strip();
            String distinct=label.isEmpty() ? "Channel "+(i+1) : label;
            while(result.contains(distinct)) distinct+=" ("+(i+1)+")";
            result.add(distinct);
        }
        return List.copyOf(result);
    }

    private static List<Double> parseTimes(String text) {
        if(text.isBlank())return List.of();
        try {
            var list=Arrays.stream(text.strip().split("[\\s,;]+")).map(Double::parseDouble).toList();
            if(list.isEmpty() || list.stream().anyMatch(d->!Double.isFinite(d)))throw new NumberFormatException();
            return list;
        }catch(NumberFormatException e){
            throw new IllegalArgumentException("Enter finite times separated by spaces or commas. Use a decimal point.");
        }
    }

    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject config) {
        var old=settings(config);
        var server=sample==null?null:sample.getServer();
        var channels=server==null?List.<String>of():channelLabels(server);
        int n=Math.max(1,channels.isEmpty()?Math.max(old.names.size(),old.thresholds.size()):channels.size());
        var prefix=new TextField(old.prefix);
        var z=combo(ZMode.values(),old.zMode);
        var useRois=new CheckBox("Restrict to the XY shapes of area annotations");
        useRois.setSelected(old.useAnnotations);
        var annotationClass=new TextField(old.annotationClass);
        annotationClass.setPromptText("All annotation classes");
        annotationClass.disableProperty().bind(useRois.selectedProperty().not());

        var grid=new GridPane();
        grid.setHgap(9);grid.setVgap(6);
        grid.addRow(0,new Label("Channel"),new Label("Column label"),new Label("Signal above"));
        var labels=new ArrayList<TextField>();
        var levels=new ArrayList<TextField>();
        for(int i=0;i<n;i++){
            String input=channels.isEmpty()?(n==1?"All":""+(i+1)):channels.get(i);
            var label=new TextField(i<old.names.size()?old.names.get(i):"");
            label.setPromptText(channels.isEmpty()?"From image":input);
            label.setAccessibleText("Column label for "+input);
            label.setPrefColumnCount(12);
            var level=numberField(old.thresholds.size()>1 && i>=old.thresholds.size()?0:old.threshold(i));
            level.setAccessibleText("Signal threshold for "+input);
            level.setPrefColumnCount(7);
            var name=new Label(input);
            name.setMaxWidth(145);
            GridPane.setHgrow(label,Priority.ALWAYS);
            grid.addRow(i+1,name,label,level);
            labels.add(label);levels.add(level);
        }
        var times=new TextArea(old.times.stream().map(String::valueOf).collect(Collectors.joining(", ")));
        times.setPrefRowCount(2);times.setWrapText(true);
        times.setPromptText("Blank uses image time metadata, or frame index if unavailable");
        var unit=combo(new String[]{"s","min","h"},old.timeUnit);
        var body=new VBox(11,
                note("Measure each frame at full resolution. Find the new rows under Annotations → Frame measurements."),
                field("Series name · rerunning replaces rows of the same series",prefix),
                field("Optical sections",z),
                useRois,annotationClass,
                note("Each selected annotation is measured separately at every time point. Overlapping regions can share pixels."),
                grid, note("Thresholds use stored intensity units. Mean and peak include all finite samples."),
                field("Time unit",unit),field("Frame times · optional",times));
        return MeasurementDialog.show(owner,Workflow.Kind.MEASURE_FRAMES,body,600,()->{
            var input=new ArrayList<Double>();
            var aliases=new ArrayList<String>();
            boolean custom=labels.stream().anyMatch(x->!x.getText().isBlank());
            for(int i=0;i<n;i++){
                var value=optionalNumber(levels.get(i),"Threshold for channel "+(i+1));
                if(value==null)throw new IllegalArgumentException("Enter a threshold for channel "+(i+1)+".");
                input.add(value);
                if(custom){
                    String alias=labels.get(i).getText().strip();
                    aliases.add(alias.isBlank()&&!channels.isEmpty()?channels.get(i):alias);
                }
            }
            var options=new Settings(input.stream().distinct().count()==1?List.of(input.getFirst()):input,
                    aliases,unit.getValue(),parseTimes(times.getText()),prefix.getText().strip(),
                    z.getValue(),useRois.isSelected(),annotationClass.getText().strip());
            if(server!=null)options.checkImage(server);
            return Workflow.JSON.toJsonTree(options).getAsJsonObject();
        });
    }

    private record Region(ROI roi, Shape shape, String name) {}
    private static List<Region> regions(ImageData<BufferedImage> image, Settings opts) {
        var server=image.getServer();
        if(!opts.useAnnotations){
            var roi=ROIs.createRectangleROI(0,0,server.getWidth(),server.getHeight(),ImagePlane.getDefaultPlane());
            return List.of(new Region(roi,null,""));
        }
        var result=new ArrayList<Region>();
        for(var obj:image.getHierarchy().getAnnotationObjects()){
            if(!hasRoi(obj)||!obj.getROI().isArea()||obj.getMetadata().containsKey(TAG)
                    ||!hasClass(obj,opts.annotationClass) ||legacyRow(obj, opts.prefix))continue;
            String name=obj.getName();
            if(name==null || name.isBlank()) name="ROI "+(result.size()+1);
            result.add(new Region(obj.getROI(),obj.getROI().getShape(),name));
        }
        if(result.isEmpty())throw new IllegalArgumentException("No matching area annotations. Check the annotation class.");
        return result;
    }

    private static boolean legacyRow(PathObject obj, String prefix) {
        // Old CI demonstrations produced untagged full-frame annotation rows.
        return prefix.matches("Series (13|14|15|17)") && obj.getName()!=null &&
                obj.getName().equals(prefix+" · "+(1+obj.getROI().getT()))
                && obj.getMeasurementList().containsKey("Frame index")
                && obj.getMeasurementList().getNames().stream().anyMatch(k->k.endsWith("above threshold percent"));
    }

    private static final class Sums {
        private long finite, signal;
        private double sum, compensation, peak=Double.NEGATIVE_INFINITY, sx, sy;
        void add(double v,double threshold,int x,int y) {
            if(!Double.isFinite(v))return;
            finite++;
            double a=v-compensation, next=sum+a;
            compensation=(next-sum)-a;
            sum=next;
            peak=Math.max(peak,v);
            if(v>threshold){ signal++; sx+=x+0.5; sy+=y+0.5; }
        }
    }

    private static void processTile(ImageServer<BufferedImage> server, Region region, int t,
            int x, int y, int w, int h, Settings opts, Sums[] channels, BooleanSupplier cancel) throws IOException {
        boolean[] selected=null;
        if(region.shape!=null){
            if(!region.shape.intersects(x,y,w,h))return;
            selected=new boolean[w*h];
            for(int j=0;j<h;j++)for(int i=0;i<w;i++)
                selected[j*w+i]=region.shape.contains(x+i+.5,y+j+.5);
        }
        int nz=opts.zMode==ZMode.FIRST?1:server.nZSlices();
        double[] row=new double[w];
        double[][] projection=null;
        if(opts.zMode==ZMode.MAX&&nz>1){
            projection=new double[channels.length][w*h];
            for(var plane:projection)Arrays.fill(plane,Double.NEGATIVE_INFINITY);
        }
        for(int z=0;z<nz;z++){
            WorkflowImageSettings.check(cancel);
            var image=server.readRegion(RegionRequest.createInstance(server.getPath(),1,x,y,w,h,z,t));
            if(image==null||image.getWidth()!=w||image.getHeight()!=h||image.getRaster().getNumBands()<channels.length)
                throw new IOException("Incomplete frame "+(t+1)+", Z "+(z+1)+" at pixel "+x+", "+y+".");
            var raster=image.getRaster();
            for(int c=0;c<channels.length;c++){
                double threshold=opts.threshold(c);
                for(int j=0;j<h;j++){
                    raster.getSamples(0,j,w,1,c,row);
                    for(int i=0;i<w;i++){
                        if(selected!=null&&!selected[j*w+i])continue;
                        double value=row[i];
                        if(projection!=null){
                            if(Double.isFinite(value)) projection[c][j*w+i]=Math.max(projection[c][j*w+i],value);
                            if(z+1<nz)continue;
                            value=projection[c][j*w+i];
                        }
                        channels[c].add(value,threshold,x+i,y+j);
                    }
                }
            }
        }
    }

    private static PathObject measureFrame(ImageServer<BufferedImage> server,Region region,Settings opts,
            int frame,double[] clock,List<String> names,BooleanSupplier cancelled) throws IOException {
        var calibration=server.getPixelCalibration();
        var roi=region.roi();
        int x0=Math.max(0,(int)Math.floor(roi.getBoundsX())),y0=Math.max(0,(int)Math.floor(roi.getBoundsY()));
        int x1=Math.min(server.getWidth(),(int)Math.ceil(roi.getBoundsX()+roi.getBoundsWidth()));
        int y1=Math.min(server.getHeight(),(int)Math.ceil(roi.getBoundsY()+roi.getBoundsHeight()));
        var sums=new Sums[server.nChannels()];
        Arrays.setAll(sums,c->new Sums());
        // Bound memory for many-channel maximum projections, including multiplexed images.
        int edge=Math.min(TILE,(int)Math.sqrt((32*1024*1024/Double.BYTES)/(double)sums.length));
        for(int y=y0;y<y1;y+=edge)for(int x=x0;x<x1;x+=edge)
            processTile(server,region,frame,x,y,Math.min(edge,x1-x),Math.min(edge,y1-y),opts,sums,cancelled);
        var obj=PathObjects.createAnnotationObject(roi.updatePlane(ImagePlane.getPlane(0,frame)));
        obj.setName(opts.prefix+" · "+(frame+1)+(region.name().isEmpty()?"":" · "+region.name()));
        obj.setClassification(CLASS);
        obj.getMetadata().put(TAG,opts.prefix);
        obj.setLocked(true);
        var xy=calibration.hasPixelSizeMicrons();
        var volume=opts.zMode==ZMode.ALL && server.nZSlices()>1 && xy && calibration.hasZSpacingMicrons();
        try(var m=obj.getMeasurementList()){
            m.put("Frame index",frame+1);
            if(clock.length>0)m.put("Time ("+opts.timeUnit+")",clock[frame]);
            for(int c=0;c<sums.length;c++){
                var ch=sums[c];
                String p=names.get(c)+" ";
                m.put(p+"finite samples",ch.finite);
                m.put(p+"threshold",opts.threshold(c));
                if(ch.finite==0)continue;
                m.put(p+"mean",ch.sum/ch.finite);
                m.put(p+"peak",ch.peak);
                m.put(p+"above threshold percent",100.0*ch.signal/ch.finite);
                if(ch.signal>0){
                    m.put(p+(xy?"centroid X um":"centroid X px"),ch.sx/ch.signal*(xy?calibration.getPixelWidthMicrons():1));
                    m.put(p+(xy?"centroid Y um":"centroid Y px"),ch.sy/ch.signal*(xy?calibration.getPixelHeightMicrons():1));
                }
                if(volume)
                    m.put(p+"signal volume um3",ch.signal*calibration.getPixelWidthMicrons()*calibration.getPixelHeightMicrons()*calibration.getZSpacingMicrons());
            }
        }
        return obj;
    }

    static List<PathObject> measure(ImageData<BufferedImage> image, Settings opts,
            BooleanSupplier cancelled, BiConsumer<Double,String> progress) throws IOException {
        var server=image.getServer();
        opts.checkImage(server);
        var areas=regions(image,opts);
        var names=opts.names.isEmpty()?channelLabels(server):opts.names;
        var clock=opts.clock(server);
        var rows=new ArrayList<PathObject>();
        for(int t=0;t<server.nTimepoints();t++){
            WorkflowImageSettings.check(cancelled);
            progress.accept((double)t/server.nTimepoints(),"Frame "+(t+1)+" of "+server.nTimepoints());
            for(var area:areas)rows.add(measureFrame(server,area,opts,t,clock,names,cancelled));
        }
        WorkflowImageSettings.check(cancelled);
        var hierarchy=image.getHierarchy();
        var previous=hierarchy.getAnnotationObjects().stream().filter(obj->opts.prefix.equals(obj.getMetadata().get(TAG))
                || (hasRoi(obj) && legacyRow(obj,opts.prefix))).toList();
        if(!previous.isEmpty())hierarchy.removeObjects(previous,true);
        hierarchy.addObjects(rows);
        return rows;
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject config, Path folder,
            BooleanSupplier cancelled, BiConsumer<Double,String> progress) throws Exception {
        var opts=settings(config);
        int[] index={0};
        return WorkflowImageObjects.process(gui,project,entries,folder.resolve("measurements.json"),"measuring frames",
                cancelled,progress,data->{
                    int i=index[0]++;
                    var rows=measure(data,opts,cancelled,(f,s)->progress.accept((i+f)/entries.size(),entries.get(i).getImageName()+" · "+s));
                    return new WorkflowImageObjects.Processed(true,Map.of("measuredObjects",rows.size(),
                            "series",opts.prefix,"frames",data.getServer().nTimepoints(),"zMode",opts.zMode,
                            "timeUnit",opts.clock(data.getServer()).length==0?"frame":opts.timeUnit));
                });
    }

    private WorkflowMeasureFrames() {}
}
