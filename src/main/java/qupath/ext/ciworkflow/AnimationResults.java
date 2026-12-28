package qupath.ext.ciworkflow;

import java.io.*;
import java.util.*;
import java.util.List;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.zip.*;
import com.google.gson.*;
import javax.imageio.ImageIO;
import static qupath.ext.ciworkflow.Workflow.*;

final class AnimationResults {
    record Item(String type,String title,List<Integer> frames,List<List<String>> table,int total){}
    private final AnimationFrames pool;
    private final Set<String> used=new HashSet<>();
    private final int limit;
    private final boolean tables;
    final List<AnimationInsights.Chart> charts=new ArrayList<>();
    private void extract(Step step,String name,String title,InputStream in){
        if(!tables||charts.size()>=24||!AnimationInsights.interesting(step.kind(),name))return;
        try(in){charts.addAll(AnimationInsights.charts(step,title,in));}
        catch(IOException|RuntimeException ex){warnings.add("Chart unavailable · "+title);}
    }
    final List<String> warnings=new ArrayList<>();

    AnimationResults(AnimationFrames pool,int limit,boolean tables){
        this.pool=pool;this.limit=limit;this.tables=tables;
    }

    List<Item> read(AnimationRun run,Step step,String imageName)throws IOException{
        charts.clear();
        var dir=run.folder(step);
        if(dir==null)return List.of();
        var items=new ArrayList<Item>();
        if(step.kind()==Kind.HCS_PLATE_QUALITY){
            if(tables)for(String name:List.of("wells","fields","gradients")){
                var file=dir.resolve(name+".csv");
                if(AnimationRun.regular(file))try(var in=Files.newInputStream(file)){
                    if(name.equals("wells"))try(var values=Files.newInputStream(file)){
                        extract(step,"/wells.csv","Plate quality",values);
                    }
                    table(in,"Plate quality · "+name,items);
                }
            }
            return items;
        }
        var file=dir.resolve(step.kind()==Kind.CONFLUENCE?"confluence.zip":"analysis.zip");
        if(!AnimationRun.regular(file))return items;
        try(var zip=new ZipFile(file.toFile())){
            var json=JsonParser.parseString(AnimationRun.text(zip,"run.json",2_000_000)).getAsJsonObject();
            if(!(json.get("artifacts") instanceof JsonArray artifacts))return items;
            for(var a:artifacts){
                pool.check.run();
                if(items.size()>=60){warnings.add(step.kind().label+" · first 60 results shown");break;}
                var object=a.getAsJsonObject();
                if(!object.has("path")||!object.has("kind"))continue;
                var entry=zip.getEntry(object.get("path").getAsString());
                if(entry==null||entry.getSize()<=0)continue;
                String kind=object.get("kind").getAsString();
                String title=object.has("title")?object.get("title").getAsString():step.kind().label;
                if(step.kind()==Kind.TRACKASTRA && run.inputs.size()>1 && !title.startsWith(imageName+" · "))continue;
                if(step.kind()==Kind.TRACKASTRA && title.startsWith(imageName+" · "))title=title.substring(imageName.length()+3);
                if(entry.getSize()>64_000_000 && !"table".equals(kind)){
                    warnings.add("Large result omitted · "+title);continue;
                }
                try(var in=zip.getInputStream(entry)){
                    if(kind.equals("table")){
                        if(tables&&entry.getSize()<=4_000_000&&AnimationInsights.interesting(step.kind(),entry.getName()))
                            try(var values=zip.getInputStream(entry)){extract(step,entry.getName(),title,values);}
                        if(tables)table(in,title,items);
                        continue;
                    }
                    if(!Set.of("image","plot","movie").contains(kind))continue;
                    String key=entry.getCrc()+"/"+entry.getSize();
                    if(!used.add(key))continue;
                    String ext=entry.getName().toLowerCase(Locale.ROOT);
                    if(ext.endsWith(".gif"))items.add(movie(in,title));
                    else {
                        String mime=ext.endsWith(".png")?"png":ext.endsWith(".svg")?"svg+xml":
                                ext.endsWith(".jpg")||ext.endsWith(".jpeg")?"jpeg":null;
                        if(mime==null){warnings.add("Unsupported result · "+title);continue;}
                        var raw=in.readNBytes(24_000_001);
                        if(raw.length>24_000_000){warnings.add("Large result omitted · "+title);continue;}
                        items.add(new Item(kind,title,List.of(pool.put(raw,mime)),List.of(),1));
                    }
                }catch(AnimationFrames.Full full){throw full;}
                catch(IOException ex){warnings.add("Could not display "+title);}
            }
        }
        return items;
    }

    record Point(int t,int id,double x,double y){}
    record Tracks(List<Point> points,int paths){}
    // Use the physical coordinates and the original frame numbers, never the GIF dimensions.
    static Tracks tracks(AnimationRun run,Step step,String imageName,AnimationFrames.Series series)throws IOException{
        if(series.planes()!=1||series.pixelWidth()==0||series.pixelHeight()==0)return null;
        var archive=WorkflowRunDirectory.archive(run.run,step.id());
        if(archive==null)return null;
        try(var zip=new ZipFile(archive.toFile())){
            var json=JsonParser.parseString(AnimationRun.text(zip,"run.json",2_000_000)).getAsJsonObject();
            String key=null;
            for(var item:json.getAsJsonArray("artifacts")){
                var a=item.getAsJsonObject();
                if(!a.has("path")||!a.get("path").getAsString().endsWith("/tracks.csv"))continue;
                if(run.inputs.size()>1 && (!a.has("title")||!a.get("title").getAsString().equals(imageName+" · Tracks")))continue;
                if(key!=null)return null;
                key=a.get("path").getAsString();
            }
            if(key==null)return null;
            var lines=AnimationRun.text(zip,key,16_000_000).lines().iterator();
            if(!lines.hasNext()||!lines.next().startsWith("Index,Track ID,Parent ID,Frame,Time s,X um,Y um,"))return null;
            var points=new ArrayList<Point>();
            var paths=new HashSet<Integer>();
            while(lines.hasNext()){
                var line=lines.next();
                if(line.isBlank())continue;
                var row=line.split(",",8);
                if(row.length<8 || points.size()>=90000)return null;
                int t=Integer.parseInt(row[3])-1;
                int id=Integer.parseInt(row[1]);
                double x=Double.parseDouble(row[5])/series.pixelWidth(),y=Double.parseDouble(row[6])/series.pixelHeight();
                if(t<0||t>=series.times()||!(x>=0&&y>=0&&x<=series.width()&&y<=series.height()))return null;
                paths.add(id);
                points.add(new Point(t,id,Math.round(x*100)/100.,Math.round(y*100)/100.));
            }
            return points.isEmpty()?null:new Tracks(points,paths.size());
        }catch(NumberFormatException e){return null;}
    }

    private void table(InputStream in,String title,List<Item> items)throws IOException{
        var csv=new String(in.readNBytes(65536),StandardCharsets.UTF_8).replace("\uFEFF","");
        var rows=new ArrayList<List<String>>();
        char sep=csv.lines().findFirst().orElse("").contains("\t")?'\t':',';
        var row=new ArrayList<String>();var cell=new StringBuilder();boolean quoted=false;
        for(int i=0;i<=csv.length()&&rows.size()<7;i++){
            char c=i==csv.length()?'\n':csv.charAt(i);
            if(c=='"'){
                if(quoted && i+1<csv.length() && csv.charAt(i+1)=='"'){cell.append(c);i++;}
                else quoted=!quoted;
            }else if(!quoted && (c==sep||c=='\n')){
                if(row.size()<64)row.add(cell.toString().strip());
                cell.setLength(0);
                if(c=='\n'){
                    if(row.stream().anyMatch(v->!v.isBlank()))rows.add(row);
                    row=new ArrayList<>();
                }
            }else if(cell.length()<100)cell.append(c);
        }
        if(rows.isEmpty())return;
        var header=rows.getFirst();
        List<Integer> columns=new ArrayList<>();
        for(int i=0;i<header.size()&&columns.size()<6;i++){
            String name=header.get(i).toLowerCase(Locale.ROOT);
            if(name.matches(".*(plate source|path|filename|password|token|secret|url|uri|credential|api key).*"))continue;
            if(title.startsWith("Plate quality")&&Set.of("plate","row","column","annotations").contains(name))continue;
            columns.add(i);
        }
        if(columns.isEmpty())return;
        var excerpt=rows.stream().map(values->columns.stream().map(i->{
            String v=i<values.size()?values.get(i):"";
            if(v.matches("(?i).*(file:|https?://|[a-z]:[/\\\\]|/users/|/home/).*"))return "[location omitted]";
            return v;
        }).toList()).toList();
        items.add(new Item("table",title, List.of(),excerpt,0));
    }

    /** Compose GIF delta frames before sampling, so seeking and pause also work offline. */
    private Item movie(InputStream in,String title)throws IOException{
        var reader=ImageIO.getImageReadersByFormatName("gif").next();
        try(var stream=ImageIO.createImageInputStream(in)){
            reader.setInput(stream);
            int total=reader.getNumImages(true);
            if(total<1||total>5000)throw new IOException("Unexpected frame count");
            var meta=reader.getStreamMetadata();
            var descriptor=meta.getAsTree(meta.getNativeMetadataFormatName()).getFirstChild();
            while(descriptor!=null && !descriptor.getNodeName().equals("LogicalScreenDescriptor"))
                descriptor=descriptor.getNextSibling();
            if(descriptor==null)throw new IOException("Missing GIF screen dimensions.");
            var size=descriptor.getAttributes();
            int w=Integer.parseInt(size.getNamedItem("logicalScreenWidth").getNodeValue());
            int h=Integer.parseInt(size.getNamedItem("logicalScreenHeight").getNodeValue());
            if(w<1||h<1||(long)w*h*total>64_000_000)throw new IOException("Oversized GIF");
            var canvas=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
            var ids=new ArrayList<Integer>();
            int wanted=Math.min(limit,total),count=pool.samples(wanted);
            long before=pool.bytes();
            // GIF frames depend on earlier frames. Sample a short contiguous prefix
            // while estimating instead of decoding every frame up to the last.
            int decoded=pool.estimating?count:total;
            for(int i=0;i<decoded;i++){
                pool.check.run();
                var m=reader.getImageMetadata(i);
                var info=m.getAsTree(m.getNativeMetadataFormatName());
                int x=0,y=0;String disposal="";
                for(var node=info.getFirstChild();node!=null;node=node.getNextSibling()){
                    var attr=node.getAttributes();
                    if(node.getNodeName().equals("ImageDescriptor")){
                        x=Integer.parseInt(attr.getNamedItem("imageLeftPosition").getNodeValue());
                        y=Integer.parseInt(attr.getNamedItem("imageTopPosition").getNodeValue());
                    }
                    if(node.getNodeName().equals("GraphicControlExtension"))
                        disposal=attr.getNamedItem("disposalMethod").getNodeValue();
                }
                if((long)reader.getWidth(i)*reader.getHeight(i)>w*h)throw new IOException("Invalid GIF bounds");
                var frame=reader.read(i);
                var previous=disposal.equals("restoreToPrevious")?canvas.copyData(null):null;
                var g=canvas.createGraphics();
                try{
                    g.drawImage(frame,x,y,null);
                    if(ids.size()<count && i==AnimationFrames.sample(ids.size(),decoded,count)){
                        var out=new ByteArrayOutputStream();ImageIO.write(canvas,"jpg",out);
                        ids.add(pool.put(out.toByteArray(),"jpeg"));
                    }
                    if(previous!=null)canvas.setData(previous);
                    if(disposal.equals("restoreToBackgroundColor")){
                        g.setColor(Color.BLACK);g.fillRect(x,y,frame.getWidth(),frame.getHeight());
                    }
                }finally{g.dispose();}
            }
            pool.extrapolate(before,wanted,ids.size());
            return new Item("movie",title,ids,List.of(),total);
        }finally{reader.dispose();}
    }
}
