package qupath.ext.ciworkflow;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.locationtech.jts.awt.ShapeWriter;
import org.locationtech.jts.geom.Geometry;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static qupath.ext.ciworkflow.WorkflowCompareSegmentations.*;

/** CI Analysis archive with tables for every object and overviews of the most discordant planes. */
final class SegmentationReport {
    private static final Color AGREED=new Color(67,221,186);
    private static final Color ONLY_A=new Color(254,193,85);
    private static final Color ONLY_B=new Color(251,106,144);
    private static final int MAX_VIEWS=6;

    private record Plane(int t,int z) implements Comparable<Plane> {
        @Override public int compareTo(Plane other){return t==other.t?Integer.compare(z,other.z):Integer.compare(t,other.t);}
    }
    private record View(double discordance,String title,Path path) {}

    static boolean edge(Geometry g,int width,int height,Settings opts) {
        if(opts.tileSize()==0)return false;
        var center=g.getCentroid();
        return near(center.getX(),width,opts) || near(center.getY(),height,opts);
    }
    private static boolean near(double p,int limit,Settings opts){
        double line=Math.rint(p/opts.tileSize())*opts.tileSize();
        return line>0 && line<limit && Math.abs(line-p)<=opts.edgeWidth();
    }

    private static Object ratio(long top,long bottom) {
        return bottom==0?"":(double)top/bottom;
    }

    private static final class Counts {
        long a,b,matched,splits,merges,edgeA,edgeB,edgeOnlyA,edgeOnlyB;
        double iou,dice;
        void add(SegmentationMatching.Result scores,List<Instance> left,List<Instance> right,
                 int width,int height,Settings opts){
            a+=left.size();b+=right.size();
            splits+=scores.splits();merges+=scores.merges();
            for(int i=0;i<left.size();i++){
                var pair=scores.left[i];
                if(pair!=null){
                    matched++;
                    iou+=pair.iou();
                    dice+=2*pair.iou()/(1+pair.iou());
                }
                if(edge(left.get(i).area(),width,height,opts)){edgeA++;if(pair==null)edgeOnlyA++;}
            }
            for(int i=0;i<right.size();i++)
                if(edge(right.get(i).area(),width,height,opts)){edgeB++;if(scores.right[i]==null)edgeOnlyB++;}
        }
        void write(BufferedWriter writer,Object imageId,String name,Object z,Object t,Settings settings)throws IOException{
            var fields=new ArrayList<>(List.of(imageId,name,z,t,a,b,matched,a-matched,b-matched,
                    ratio(2*matched,a+b),matched==0?"":iou/matched,matched==0?"":dice/matched,splits,merges));
            if(settings.reference())fields.addAll(List.of(matched,b-matched,a-matched,ratio(matched,b),ratio(matched,a),ratio(2*matched,a+b)));
            if(settings.tileSize()>0){
                long n=edgeA+edgeB,lost=edgeOnlyA+edgeOnlyB;
                fields.addAll(List.of(edgeA,edgeOnlyA,edgeB,edgeOnlyB,ratio(lost,n),ratio(a+b-2*matched-lost,a+b-n)));
            }
            row(writer,fields.toArray());
        }
    }

    private static void heading(BufferedWriter out,Settings opts)throws IOException{
        out.write("Image ID,Image,Z (1-based),Frame (1-based),A objects,B objects,Matched,A only,B only,Agreement,Mean matched IoU,Mean matched Dice,Possible splits,Possible merges");
        if(opts.reference())out.write(",TP,FP,FN,Precision,Recall,F1");
        if(opts.tileSize()>0)out.write(",Edge A,Edge A only,Edge B,Edge B only,Unmatched fraction near seams,Unmatched fraction away from seams");
        out.newLine();
    }
    private static void row(BufferedWriter writer,Object... values)throws IOException{
        boolean first=true;
        for(var value:values){
            if(!first)writer.write(',');
            first=false;
            String s=value.toString();
            if(s.indexOf(',')>=0||s.indexOf('\n')>=0||s.indexOf('"')>=0||s.indexOf('\r')>=0)
                writer.write("\""+s.replace("\"","\"\"")+"\"");
            else writer.write(s);
        }
        writer.newLine();
    }

    private static void object(BufferedWriter writer,ProjectImageEntry<?> entry,Instance x,Instance y,
                               SegmentationMatching.Pair pair,int parts,int parents,int width,int height,Settings opts)throws IOException {
        var i=x==null?y:x;
        var a=x==null?null:x.area().getCentroid();
        var b=y==null?null:y.area().getCentroid();
        row(writer,entry.getID(),entry.getImageName(),i.z()+1,i.t()+1,x==null?"":x.id(),y==null?"":y.id(),
                x==null?"B only":y==null?"A only":"Matched",pair==null?"":pair.iou(),pair==null?"":2*pair.iou()/(1+pair.iou()),
                a==null?"":a.getX(),a==null?"":a.getY(),b==null?"":b.getX(),b==null?"":b.getY(),
                parts<0?"":parts,parents<0?"":parents,
                x==null||opts.tileSize()==0?"":edge(x.area(),width,height,opts),
                y==null||opts.tileSize()==0?"":edge(y.area(),width,height,opts));
    }

    private static Map<Plane,List<Instance>> planes(List<Instance> items){
        var planes=new TreeMap<Plane,List<Instance>>();
        for(var i:items)planes.computeIfAbsent(new Plane(i.t(),i.z()),k->new ArrayList<>()).add(i);
        return planes;
    }

    static void create(List<ProjectImageEntry<BufferedImage>> entries,Settings opts,List<String> ids,Path folder,
                       BooleanSupplier cancel,BiConsumer<Double,String> progress)throws Exception{
        var started=Instant.now();
        var summary=folder.resolve("summary.csv");
        var byPlane=folder.resolve("planes.csv");
        var matches=folder.resolve("matches.csv");
        var views=new PriorityQueue<View>(Comparator.comparingDouble(View::discordance));
        int seq=0;
        long totalA=0,totalB=0,totalMatched=0;
        try(var perImage=Files.newBufferedWriter(summary);var perPlane=Files.newBufferedWriter(byPlane);
            var objects=Files.newBufferedWriter(matches)){
            heading(perImage,opts);heading(perPlane,opts);
            row(objects,"Image ID","Image","Z (1-based)","Frame (1-based)","A object ID","B object ID","Status","IoU","Dice",
                    "A X px","A Y px","B X px","B Y px","B fragments per A","A fragments per B","A at seam","B at seam");
            for(int i=0;i<entries.size();i++){
                WorkflowImageSettings.check(cancel);
                var e=entries.get(i);
                progress.accept((double)i/entries.size(),e.getImageName()+" · Comparing objects");
                var left=planes(load(folder,ids.get(0),e.getID(),opts.nuclei(),cancel));
                var right=planes(load(folder,ids.get(1),e.getID(),opts.nuclei(),cancel));
                var keys=new java.util.TreeSet<>(left.keySet());
                keys.addAll(right.keySet());
                var all=new Counts();
                try(var server=e.readImageData().getServer()){
                    int w=server.getWidth(),h=server.getHeight();
                    for(var k:keys){
                        WorkflowImageSettings.check(cancel);
                        var a=left.getOrDefault(k,List.of());
                        var b=right.getOrDefault(k,List.of());
                        var scores=SegmentationMatching.compare(a,b,opts.iou(),cancel);
                        var counts=new Counts();
                        counts.add(scores,a,b,w,h,opts);
                        counts.write(perPlane,e.getID(),e.getImageName(),k.z+1,k.t+1,opts);
                        all.add(scores,a,b,w,h,opts);
                        for(int j=0;j<a.size();j++){
                            if((j&1023)==0)WorkflowImageSettings.check(cancel);
                            var pair=scores.left[j];
                            object(objects,e,a.get(j),pair==null?null:b.get(pair.b()),pair,scores.parts[j],
                                    pair==null?-1:scores.parents[pair.b()],w,h,opts);
                        }
                        for(int j=0;j<b.size();j++)if(scores.right[j]==null)
                            object(objects,e,null,b.get(j),null,-1,scores.parents[j],w,h,opts);
                        double difference=1-2.0*counts.matched/(counts.a+counts.b);
                        if(views.size()<MAX_VIEWS || difference>views.peek().discordance()){
                            String title=e.getImageName()+" · Z "+(k.z+1)+" · frame "+(k.t+1);
                            var file=folder.resolve("overlay-"+(++seq)+".png");
                            var picture=overview(server,k,a,b,scores,opts,cancel);
                            if(!ImageIO.write(picture,"PNG",file.toFile()))throw new IOException("Unable to write comparison overview.");
                            if(views.size()==MAX_VIEWS)Files.delete(views.remove().path);
                            views.add(new View(difference,title,file));
                        }
                    }
                }
                all.write(perImage,e.getID(),e.getImageName(),"","",opts);
                totalA+=all.a;totalB+=all.b;totalMatched+=all.matched;
            }
        }
        WorkflowImageSettings.check(cancel);
        progress.accept(.98,"Writing comparison tables and overlays");
        String text="Compare Segmentations\nA = "+ids.get(0)+" · "+totalA+" objects\nB = "+ids.get(1)+" · "+totalB+" objects\n"
                +totalMatched+" one-to-one matches at IoU ≥ "+opts.iou()+". "+(opts.reference()?
                "A is the designated reference.":"These scores describe agreement without a reference.")+
                "\nMatching maximizes the number of pairs, then total IoU, per image, Z and frame. "
                +"Agreement = 2 × matched / (A + B). Mean IoU and Dice use only matched pairs. Undefined ratios are blank."
                +"\nA possible split has two or more B fragments. A possible merge has two or more A fragments. "
                +"Each fragment overlaps at least half the area of the smaller object."
                +(opts.tileSize()>0?"\nSeams are internal grid lines every "+opts.tileSize()+" px from (0,0). "
                +"The edge band includes centroids within "+opts.edgeWidth()+" px. Fractions count unmatched objects on both sides.":"")
                +"\nOverlays show up to six planes with the lowest agreement in the first channel. "
                +"Planes without any objects in either segmentation are omitted. Counts per image include empty images.";
        archive(folder,views,List.of(summary,byPlane,matches),text,started,ids,opts);
        progress.accept(1.0,totalMatched+" matched · "+(totalA-totalMatched)+" only A · "+(totalB-totalMatched)+" only B");
    }

    private static BufferedImage overview(qupath.lib.images.servers.ImageServer<BufferedImage> server,Plane plane,
            List<Instance> a,List<Instance> b,SegmentationMatching.Result scores,Settings opts,BooleanSupplier cancel)throws IOException{
        int width=server.getWidth(),height=server.getHeight();
        double downsample=Math.max(1.0,Math.max(width/1400.0,height/1000.0));
        var input=server.readRegion(RegionRequest.createInstance(server.getPath(),downsample,0,0,width,height,plane.z,plane.t));
        if(input==null)throw new IOException("Unable to read the comparison background.");
        int w=input.getWidth(),h=input.getHeight();
        var rgb=new BufferedImage(Math.max(w,530),h+48,BufferedImage.TYPE_INT_RGB);
        var g=rgb.createGraphics();
        try {
            g.setColor(new Color(16,30,31));g.fillRect(0,0,rgb.getWidth(),rgb.getHeight());
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
            g.setFont(new Font(Font.SANS_SERIF,Font.BOLD,15));
            int matched=scores.count();
            int start=16;
            for(var item:List.of(Map.entry(AGREED,"Matched "+matched),Map.entry(ONLY_A,"A only "+(a.size()-matched)),Map.entry(ONLY_B,"B only "+(b.size()-matched)))){
                g.setColor(item.getKey());g.fillOval(start,19,10,10);
                g.drawString(item.getValue(),start+17,30);
                start+=170;
            }
            int left=(rgb.getWidth()-w)/2;
            var raw=input.getRaster();
            double min=Double.POSITIVE_INFINITY,max=Double.NEGATIVE_INFINITY;
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                var v=raw.getSampleDouble(x,y,0);
                if(Double.isFinite(v)){min=Math.min(v,min);max=Math.max(v,max);}
            }
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                double v=raw.getSampleDouble(x,y,0);
                int grey=Double.isFinite(v)&&max>min?(int)(130*(v-min)/(max-min)):0;
                rgb.setRGB(left+x,y+48,grey*0x010101);
            }
            g.translate(left,48);
            g.clipRect(0,0,w,h);
            g.scale((double)w/width,(double)h/height);
            g.setStroke(new BasicStroke((float)(1.15*downsample)));
            if(opts.tileSize()>0){
                g.setColor(new Color(255,255,255,90));
                for(long i=opts.tileSize();i<width;i+=opts.tileSize())g.drawLine((int)i,0,(int)i,height);
                for(long i=opts.tileSize();i<height;i+=opts.tileSize())g.drawLine(0,(int)i,width,(int)i);
            }
            var writer=new ShapeWriter();
            writer.setRemoveDuplicatePoints(true);
            writer.setDecimation(.35*downsample);
            for(int j=0;j<a.size();j++)if(scores.left[j]!=null){
                WorkflowImageSettings.check(cancel);
                draw(g,writer,a.get(j).area(),AGREED,false);
                draw(g,writer,b.get(scores.left[j].b()).area(),AGREED,false);
            }
            for(int j=0;j<a.size();j++)if(scores.left[j]==null){
                WorkflowImageSettings.check(cancel);
                draw(g,writer,a.get(j).area(),ONLY_A,true);
            }
            for(int j=0;j<b.size();j++)if(scores.right[j]==null){
                WorkflowImageSettings.check(cancel);
                draw(g,writer,b.get(j).area(),ONLY_B,true);
            }
        }finally{g.dispose();}
        return rgb;
    }

    private static void draw(Graphics2D g,ShapeWriter writer,Geometry geom,Color color,boolean fill){
        var shape=writer.toShape(geom);
        if(fill){
            g.setColor(new Color(color.getRed(),color.getGreen(),color.getBlue(),75));
            g.fill(shape);
        }
        g.setColor(color);g.draw(shape);
    }

    private static void archive(Path folder,PriorityQueue<View> views,List<Path> tables,String text,
            Instant started,List<String> ids,Settings opts)throws IOException{
        var output=folder.resolve("analysis.zip");
        var tmp=Files.createTempFile(folder,"comparison-",".tmp");
        try{
            try(var zip=new ZipOutputStream(Files.newOutputStream(tmp),StandardCharsets.UTF_8)){
                var request=new JsonObject();
                request.addProperty("input_label","Compare Segmentations");
                request.add("sources",new JsonObject());
                request.add("comparison_steps",Workflow.JSON.toJsonTree(ids));
                request.add("settings",Workflow.JSON.toJsonTree(opts));
                var manifest=new JsonObject();
                manifest.addProperty("version",1);
                manifest.addProperty("language","GROOVY");
                manifest.addProperty("runtime_version","CI Workflow · Compare Segmentations");
                manifest.addProperty("started_at",started.toString());
                manifest.addProperty("exit_code",0);
                manifest.addProperty("has_results",true);
                manifest.addProperty("measurement_snapshots",false);
                var artifacts=new JsonArray();
                for(var view:views.stream().sorted(Comparator.comparingDouble(View::discordance).reversed().thenComparing(View::title)).toList())
                    artifact(zip,artifacts,"image",view.title(),view.path());
                var names=List.of("Comparison by image","Comparison by plane","Object matches");
                for(int i=0;i<tables.size();i++)artifact(zip,artifacts,"table",names.get(i),tables.get(i));
                manifest.add("artifacts",artifacts);
                put(zip,"request.json",Workflow.JSON.toJson(request));
                put(zip,"script.groovy","// Generated by the native Compare Segmentations workflow step.\n");
                put(zip,"text.txt",text);
                put(zip,"run.json",Workflow.JSON.toJson(manifest));
            }
            Files.move(tmp,output);
        }finally{Files.deleteIfExists(tmp);}
        for(var table:tables)Files.delete(table);
        for(var view:views)Files.delete(view.path());
    }

    private static void artifact(ZipOutputStream zip,JsonArray list,String kind,String title,Path path)throws IOException{
        var spec=new JsonObject();
        String key="results/"+(list.size()+1)+"/"+path.getFileName();
        spec.addProperty("title",title);spec.addProperty("kind",kind);spec.addProperty("path",key);
        zip.putNextEntry(new ZipEntry(key));Files.copy(path,zip);zip.closeEntry();
        list.add(spec);
    }
    private static void put(ZipOutputStream zip,String key,String value)throws IOException{
        zip.putNextEntry(new ZipEntry(key));zip.write(value.getBytes(StandardCharsets.UTF_8));zip.closeEntry();
    }
    private SegmentationReport() {}
}
