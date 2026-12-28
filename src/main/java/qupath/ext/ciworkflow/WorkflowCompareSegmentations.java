package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.CheckBox;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathCellObject;
import qupath.lib.objects.PathObject;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.roi.interfaces.ROI;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

/** Compare two directly connected object generators without mixing their project hierarchies. */
public final class WorkflowCompareSegmentations {
    record Settings(double iou, boolean reference, boolean nuclei, int tileSize, double edgeWidth, boolean reverse) {
        Settings {
            if (!(iou>0 && iou<=1)) throw new IllegalArgumentException("IoU must be greater than zero and at most one.");
            if (tileSize < 0 || tileSize == 1) throw new IllegalArgumentException("Use zero or a tile width of at least two pixels.");
            if (edgeWidth<0 || tileSize>0 && (edgeWidth<=0 || edgeWidth>=tileSize/2.0))
                throw new IllegalArgumentException("Choose a positive edge band narrower than half a tile.");
        }
    }

    private static double orDefault(JsonObject json,String key,double fallback) {
        var n=number(json,key);
        return n==null ? fallback : n;
    }

    static Settings settings(JsonObject json) {
        double tile=orDefault(json,"tileSize",0);
        if(tile!=Math.rint(tile) || tile>Integer.MAX_VALUE)
            throw new IllegalArgumentException("Tile width must be a whole number of pixels.");
        return new Settings(orDefault(json,"iou",.5),flag(json,"reference",false),flag(json,"nuclei",false),
                (int)tile,orDefault(json,"edgeWidth",8),flag(json,"reverse",false));
    }

    public static void validate(JsonObject config) { settings(config); }
    public static void validateRunSettings(JsonObject config) { validate(config); }

    private static List<String> sources(Workflow workflow,String id) {
        return workflow.links().stream().filter(e->e.port()==Workflow.Port.OBJECTS && e.target().equals(id))
                .map(Workflow.Link::source).distinct().toList();
    }

    static JsonObject withSources(Workflow workflow,String id,JsonObject settings) {
        var config=settings.deepCopy();
        var ids=sources(workflow,id);
        config.add("_comparisonInputs",Workflow.JSON.toJsonTree(ids));
        return config;
    }

    private static List<String> ordered(JsonObject config,boolean reverse) {
        var ids=names(config,"_comparisonInputs");
        return reverse ? ids.reversed():ids;
    }

    private static double required(TextField field,String label) {
        var value=optionalNumber(field,label);
        if(value==null)throw new IllegalArgumentException("Enter "+label.toLowerCase(java.util.Locale.ROOT)+".");
        return value;
    }

    public static JsonObject configure(QuPathGUI gui,Window owner,ImageData<BufferedImage> sample,JsonObject config) {
        var old=settings(config);
        var order=note("");
        order.setStyle("-fx-font-weight:bold; -fx-padding:10; -fx-background-color:rgba(37,156,132,0.15); -fx-background-radius:6;");
        var reverse=new CheckBox("Swap A and B");
        reverse.setSelected(old.reverse());
        Runnable refresh=()->{
            var ids=ordered(config,reverse.isSelected());
            order.setText(ids.size()==2 ? "A     "+ids.get(0)+"\nB     "+ids.get(1) :
                    "Connect two Objects outputs from separate segmentation steps on the same images.");
        };
        reverse.setOnAction(e->refresh.run());
        refresh.run();
        var truth=new CheckBox("Treat A as a verified reference");
        truth.setSelected(old.reference());
        var nuclei=new CheckBox("Use nuclei for cells");
        nuclei.setSelected(old.nuclei());
        var iou=numberField(old.iou());
        var tile=new TextField(Integer.toString(old.tileSize()));
        var width=numberField(old.edgeWidth());
        width.disableProperty().bind(tile.textProperty().isEqualTo("0"));
        var content=new VBox(9,order,reverse,truth,
                note("Without an independent reference, the result describes agreement only. Match objects separately for each image, Z slice and time point."),
                nuclei,note("Non-cell detections and annotations use their own area. Point detections cannot be compared by area."),
                field("Minimum intersection over union (IoU)",iou),
                field("Tile spacing in full-resolution pixels · 0 disables the grid",tile),
                field("Distance to an interior grid line in pixels",width),
                note("Use the effective tile stride after overlap. The grid starts at the image origin. Results include tables and overlays of the least similar planes."));
        return MeasurementDialog.show(owner,Workflow.Kind.COMPARE_SEGMENTATIONS,content,505,()->{
            var result=config.deepCopy();
            result.addProperty("iou",required(iou,"IoU"));
            double size=required(tile,"Tile spacing");
            result.addProperty("tileSize",size);
            result.addProperty("edgeWidth",size==0?old.edgeWidth():required(width,"Edge width"));
            result.addProperty("reference",truth.isSelected());
            result.addProperty("nuclei",nuclei.isSelected());
            result.addProperty("reverse",reverse.isSelected());
            return Workflow.JSON.toJsonTree(settings(result)).getAsJsonObject();
        });
    }

    record Instance(UUID id, int z, int t, Geometry area) {}
    private static final int MAGIC=0x43495331; // CIS1
    private static final String DIRECTORY="comparison";
    private static final int MAX_BYTES=128*1024*1024;

    private static Path file(Path folder,String id,String extension) {
        String key=UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)).toString();
        return folder.resolve(DIRECTORY).resolve(key+extension);
    }

    private static DataOutputStream output(Path path) throws IOException {
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)));
    }
    private static DataInputStream input(Path path) throws IOException {
        return new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
    }
    private static void writeId(DataOutputStream stream,UUID id)throws IOException {
        stream.writeLong(id.getMostSignificantBits());
        stream.writeLong(id.getLeastSignificantBits());
    }
    private static UUID readId(DataInputStream stream)throws IOException {
        return new UUID(stream.readLong(),stream.readLong());
    }

    private static List<PathObject> candidates(ProjectImageEntry<BufferedImage> entry) throws IOException {
        if(!entry.hasImageData())return List.of();
        return entry.readHierarchy().getAllObjects(false).stream()
                .filter(o->(o.isAnnotation() || o.isDetection()) && hasRoi(o)).toList();
    }

    /** Snapshot each needed upstream step once, even when several comparisons share it. */
    static final class Snapshots {
        private final Workflow workflow;
        private final Set<String> producers=new HashSet<>();
        Snapshots(Workflow workflow) {
            this.workflow=workflow;
            for(var step:workflow.steps()) if(comparing(step))producers.addAll(sources(workflow,step.id()));
        }
        private boolean comparing(Workflow.Step step) {
            return !step.bypass() && step.kind()==Workflow.Kind.COMPARE_SEGMENTATIONS;
        }
        boolean needs(String id) { return producers.contains(id); }

        JsonObject configure(String id,JsonObject config) {
            if(!comparing(workflow.step(id)))return config;
            return withSources(workflow,id,config);
        }

        void before(String id,List<ProjectImageEntry<BufferedImage>> entries,Path folder,BooleanSupplier cancelled) throws IOException {
            if(!needs(id))return;
            Files.createDirectory(folder.resolve(DIRECTORY));
            for(var e:entries){
                WorkflowImageSettings.check(cancelled);
                try(var stream=output(file(folder,e.getID(),".before"))){
                    var rows=candidates(e);
                    stream.writeInt(rows.size());
                    for(var row:rows)writeId(stream,row.getID());
                }
            }
        }

        void after(String id,List<ProjectImageEntry<BufferedImage>> entries,Path folder,BooleanSupplier cancelled) throws IOException {
            if(!needs(id))return;
            boolean watershed=workflow.step(id).kind()==Workflow.Kind.WATERSHED;
            boolean dl=workflow.step(id).kind()==Workflow.Kind.SEGMENTATION;
            for(var e:entries){
                WorkflowImageSettings.check(cancelled);
                var path=file(folder,e.getID(),".before");
                if(!Files.isRegularFile(path))throw new IOException("Cannot compare "+id+" because it changed the image identity.");
                Set<UUID> previous=new HashSet<>();
                try(var stream=input(path)){
                    int count=stream.readInt();
                    for(int i=0;i<count;i++)previous.add(readId(stream));
                }
                var rows=candidates(e).stream().filter(o->!previous.contains(o.getID()))
                        .filter(o->!watershed || o.isDetection())
                        .filter(o->!dl || !o.isAnnotation() || !"Workflow segmentation region".equals(o.getName())).toList();
                try(var stream=output(file(folder,e.getID(),".wkb"))){
                    write(stream,e.getID(),rows,cancelled);
                }
                Files.delete(path);
            }
        }
    }

    private static void writeArea(DataOutputStream out,ROI roi,WKBWriter writer) throws IOException {
        if(roi==null){out.writeInt(0);return;}
        if(!roi.isArea())throw new IllegalArgumentException("Compare Segmentations needs area objects. Point and line objects have no IoU.");
        var geom=roi.getGeometry();
        if(!geom.isValid())geom=GeometryFixer.fix(geom);
        if(geom.isEmpty() || !(geom.getArea()>0))throw new IllegalArgumentException("An object has no valid area.");
        var bytes=writer.write(geom);
        if(bytes.length>MAX_BYTES)throw new IOException("A comparison outline is too large to store.");
        out.writeInt(bytes.length);out.write(bytes);
    }

    static void write(DataOutputStream out,String entry,List<PathObject> objects,BooleanSupplier cancelled) throws IOException {
        out.writeInt(MAGIC);out.writeUTF(entry);out.writeInt(objects.size());
        var writer=new WKBWriter();
        for(var obj:objects){
            WorkflowImageSettings.check(cancelled);
            writeId(out,obj.getID());
            out.writeInt(obj.getROI().getZ());out.writeInt(obj.getROI().getT());
            writeArea(out,obj.getROI(),writer);
            boolean cell=obj instanceof PathCellObject;
            out.writeBoolean(cell);
            if(cell)writeArea(out,((PathCellObject)obj).getNucleusROI(),writer);
        }
    }

    private static Geometry readArea(DataInputStream in,WKBReader reader,boolean keep) throws IOException {
        int n=in.readInt();
        if(n<0||n>MAX_BYTES)throw new IOException("Invalid comparison geometry size.");
        if(n==0)return null;
        if(!keep){in.skipNBytes(n);return null;}
        byte[] bytes=in.readNBytes(n);
        if(bytes.length!=n)throw new EOFException("Incomplete comparison geometry.");
        try{return reader.read(bytes);}
        catch(org.locationtech.jts.io.ParseException e){throw new IOException("Invalid comparison geometry.",e);}
    }

    static List<Instance> read(DataInputStream in,String entry,boolean nuclei,BooleanSupplier cancelled) throws IOException {
        if(in.readInt()!=MAGIC || !in.readUTF().equals(entry))throw new IOException("Wrong segmentation snapshot for this image.");
        int n=in.readInt();
        if(n<0)throw new IOException("Invalid comparison count.");
        var reader=new WKBReader();
        var rows=new ArrayList<Instance>();
        for(int i=0;i<n;i++){
            WorkflowImageSettings.check(cancelled);
            var id=readId(in);int z=in.readInt(),t=in.readInt();
            var geom=readArea(in,reader,true);
            if(in.readBoolean()){
                var nucleus=readArea(in,reader,nuclei);
                if(nuclei)geom=nucleus;
            }
            if(geom==null)throw new IllegalArgumentException("A cell has no nucleus. Disable Use nuclei for cells.");
            rows.add(new Instance(id,z,t,geom));
        }
        if(in.read()!=-1)throw new IOException("Unexpected bytes after the segmentation snapshot.");
        return rows;
    }

    static List<Instance> load(Path folder,String source,String entry,boolean nuclei,BooleanSupplier cancelled)throws IOException{
        if(!source.matches("[a-zA-Z0-9_-]{1,60}"))throw new IllegalArgumentException("Invalid segmentation step ID.");
        var root=folder.getParent().toRealPath();
        var path=file(root.resolve(source),entry,".wkb");
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||!path.toRealPath().startsWith(root))
            throw new IOException("Both segmentations must run on the same project images. Missing snapshot for "+source+", image "+entry+".");
        try(var in=input(path)){return read(in,entry,nuclei,cancelled);}
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui,Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries,JsonObject config,Path folder,
            BooleanSupplier cancelled,BiConsumer<Double,String> progress)throws Exception{
        var opts=settings(config);
        var ids=ordered(config,opts.reverse);
        if(ids.size()!=2)throw new IllegalArgumentException("Connect two different Objects sources to Compare Segmentations.");
        SegmentationReport.create(entries,opts,ids,folder,cancelled,progress);
        return List.copyOf(entries);
    }

    private WorkflowCompareSegmentations() {}
}
