package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** A display-only summary of the saved source step. Never changes the well selection. */
record AnimationPlate(String plate,String focus,List<String> rows,List<String> columns,
                      List<Well> wells,int fields,int acquired,int missing) {
    record Well(String id,int row,int column,String condition,boolean selected,int fields,int media,String entryId) {}
    private record Position(String row,int column) {}
    private static final Pattern POSITION=Pattern.compile("([A-Za-z]+)([0-9]+)");

    private static Position position(String key){
        var m=POSITION.matcher(key);
        if(!m.matches() || m.group(2).length()>7)return null;
        return new Position(m.group(1).toUpperCase(Locale.ROOT),Integer.parseInt(m.group(2)));
    }

    private static String metadata(ProjectImageEntry<?> entry,String key){
        return Objects.toString(entry.getMetadata().get("HCS "+key),"");
    }

    static AnimationPlate build(AnimationRun run,AnimationRun.Input input,AnimationFrames pool)throws IOException{
        var current=run.entry(input.ref());
        if(current==null)return null;
        var step=run.graph.step(input.step());
        var focus=position(metadata(current,"well"));
        if(focus==null)return null;
        var plate=metadata(current,"plate");
        var replicate=metadata(current,"replicate");
        var location=metadata(current,"plate source");
        var counts=new LinkedHashMap<Position,Integer>();
        var images=new LinkedHashMap<Position,ProjectImageEntry<BufferedImage>>();
        for(var ref:run.refs.getOrDefault(step.id(),List.of())){
            var entry=run.entry(ref);
            if(entry==null||!metadata(entry,"plate").equals(plate)||!metadata(entry,"replicate").equals(replicate)
                    ||!metadata(entry,"plate source").equals(location))continue;
            var well=position(metadata(entry,"well"));
            if(well==null)continue;
            counts.merge(well,1,Integer::sum);
            images.putIfAbsent(well,entry);
        }
        // The start well uses the explicitly selected field. All other wells use the
        // first field in saved routing order for both their thumbnail and replay.
        images.put(focus,current);
        var content=new LinkedHashMap<Position,String>();
        var selected=new HashSet<Position>();
        if(step.settings().has("wells")){
            for(var item:step.settings().getAsJsonObject("wells").entrySet()){
                var pos=position(item.getKey());
                if(pos==null)continue;
                var cell=item.getValue().getAsJsonObject();
                content.put(pos,cell.has("content")?cell.get("content").getAsString():"E");
                if(cell.has("selected")&&cell.get("selected").getAsBoolean())selected.add(pos);
            }
        }
        images.forEach((well,image)->content.putIfAbsent(well,metadata(image,"well content")));
        if(content.isEmpty()||!content.containsKey(focus))return null;
        var rows=content.keySet().stream().map(Position::row).distinct()
                .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())).toList();
        var cols=content.keySet().stream().map(Position::column).distinct().sorted().toList();
        if((long)rows.size()*cols.size()>20000)return null;
        var columns=cols.stream().map(n->String.format(Locale.ROOT,"%02d",n)).toList();
        var wells=new ArrayList<Well>();
        String chosen="";
        int missing=0,done=0;
        for(var pos:content.keySet()){
            int col=cols.indexOf(pos.column());
            String id=pos.row()+columns.get(col);
            if(pos.equals(focus))chosen=id;
            int media=-1;
            var entry=images.get(pos);
            if(entry!=null){
                pool.check.run();
                pool.status.accept("Overview · "+id+" · "+(++done)+" / "+images.size());
                try(var server=entry.getServerBuilder().build()){
                    int w=server.getWidth(),h=server.getHeight();
                    double ds=Math.max(1,Math.max(w,h)/160.);
                    var region=RegionRequest.createInstance(server.getPath(),ds,0,0,w,h,server.nZSlices()/2,0);
                    var rgb=AnimationFrames.display(server,server.readRegion(region),-1,new HashMap<>());
                    var out=new ByteArrayOutputStream();
                    ImageIO.write(rgb,"jpg",out);
                    media=pool.put(out.toByteArray(),"jpeg");
                }catch(CancellationException|AnimationFrames.Full ex){throw ex;}
                catch(Exception e){missing++;}
            }
            wells.add(new Well(id,rows.indexOf(pos.row()),col,content.get(pos),selected.contains(pos),
                    counts.getOrDefault(pos,0),media,entry==null?"":entry.getID()));
        }
        return new AnimationPlate(plate,chosen,rows,columns,wells,counts.values().stream().mapToInt(i->i).sum(),counts.size(),missing);
    }
}
