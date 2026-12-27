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
    record Field(String key,String entryId,String label,int thumbnail) {}
    record Well(String id,int row,int column,String condition,boolean selected,int fields,int media,List<Field> choices) {}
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

    /** Only entries recorded by the chosen step for this physical plate and replicate. */
    private static Map<Position,List<ProjectImageEntry<BufferedImage>>> entries(AnimationRun run,AnimationRun.Input input){
        var current=run.entry(input.ref());
        var wells=new LinkedHashMap<Position,List<ProjectImageEntry<BufferedImage>>>();
        if(current==null)return wells;
        var plate=metadata(current,"plate");
        var replicate=metadata(current,"replicate");
        var location=metadata(current,"plate source");
        for(var ref:run.refs.getOrDefault(input.step(),List.of())){
            var entry=run.entry(ref);
            if(entry==null||!metadata(entry,"plate").equals(plate)||!metadata(entry,"replicate").equals(replicate)
                    ||!metadata(entry,"plate source").equals(location))continue;
            var well=position(metadata(entry,"well"));
            if(well!=null)wells.computeIfAbsent(well,k->new ArrayList<>()).add(entry);
        }
        return wells;
    }

    static List<Integer> counts(AnimationRun run,AnimationRun.Input input){
        return entries(run,input).values().stream().map(List::size).toList();
    }

    private static String label(ProjectImageEntry<?> entry,int ordinal){
        String name=entry.getImageName();
        int last=name.lastIndexOf(" / ");
        if(last>=0 && last+3<name.length())return name.substring(last+3);
        String field=metadata(entry,"field");
        String suffix=field.substring(field.lastIndexOf('/')+1);
        return "Field "+(suffix.isBlank()?Integer.toString(ordinal):suffix);
    }

    private static int thumbnail(ProjectImageEntry<BufferedImage> entry,AnimationFrames pool)throws IOException{
        pool.check.run();
        try(var server=entry.getServerBuilder().build()){
            int w=server.getWidth(),h=server.getHeight();
            double ds=Math.max(1,Math.max(w,h)/160.);
            var region=RegionRequest.createInstance(server.getPath(),ds,0,0,w,h,server.nZSlices()/2,0);
            var rgb=AnimationFrames.display(server.getMetadata(),server.readRegion(region),-1,new HashMap<>());
            var out=new ByteArrayOutputStream();
            ImageIO.write(rgb,"jpg",out);
            return pool.put(out.toByteArray(),"jpeg");
        }catch(CancellationException|AnimationFrames.Full ex){throw ex;}
        catch(Exception e){return -1;}
    }

    static AnimationPlate build(AnimationRun run,AnimationRun.Input input,AnimationFrames pool)throws IOException{
        return build(run,input,pool,1);
    }

    static AnimationPlate build(AnimationRun run,AnimationRun.Input input,AnimationFrames pool,int fieldLimit)throws IOException{
        var current=run.entry(input.ref());
        if(current==null)return null;
        var step=run.graph.step(input.step());
        var focus=position(metadata(current,"well"));
        if(focus==null)return null;
        var plate=metadata(current,"plate");
        var images=entries(run,input);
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
        images.forEach((well,image)->content.putIfAbsent(well,metadata(image.getFirst(),"well content")));
        if(content.isEmpty()||!content.containsKey(focus))return null;
        var rows=content.keySet().stream().map(Position::row).distinct()
                .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())).toList();
        var cols=content.keySet().stream().map(Position::column).distinct().sorted().toList();
        if((long)rows.size()*cols.size()>20000)return null;
        var columns=cols.stream().map(n->String.format(Locale.ROOT,"%02d",n)).toList();
        var wells=new ArrayList<Well>();
        String chosen="";
        long before=pool.bytes();
        int total=images.values().stream().mapToInt(entries->Math.min(entries.size(),fieldLimit)).sum();
        int thumbs=0,sampled=0;
        int missing=0,done=0;
        for(var pos:content.keySet()){
            int col=cols.indexOf(pos.column());
            String id=pos.row()+columns.get(col);
            if(pos.equals(focus))chosen=id;
            var available=images.getOrDefault(pos,List.of());
            var choices=new ArrayList<Field>();
            int media=-1;
            if(!available.isEmpty()){
                pool.status.accept("Overview · "+id+" · "+(++done)+" / "+images.size());
                var representative=pos.equals(focus)?current:available.getFirst();
                // Reserve a slot for the explicitly selected starting field, even when it is last.
                int extra=fieldLimit-1;
                for(int i=0;i<available.size();i++){
                    var entry=available.get(i);
                    boolean main=entry.getID().equals(representative.getID());
                    if(!main && extra==0)continue;
                    if(!main)extra--;
                    int thumb=0;
                    int index=thumbs++;
                    if(!pool.estimating || index==AnimationFrames.sample(sampled,total,Math.min(5,total))){
                        thumb=thumbnail(entry,pool);
                        sampled++;
                    }
                    if(main)media=thumb;
                    choices.add(new Field(main?id:id+"/"+i,entry.getID(),label(entry,i+1),thumb));
                }
                if(media<0)missing++;
            }
            wells.add(new Well(id,rows.indexOf(pos.row()),col,content.get(pos),selected.contains(pos),
                    available.size(),media,choices));
        }
        pool.extrapolate(before,thumbs,sampled);
        return new AnimationPlate(plate,chosen,rows,columns,wells,images.values().stream().mapToInt(List::size).sum(),images.size(),missing);
    }
}
