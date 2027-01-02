package qupath.ext.ciworkflow;

import qupath.lib.objects.PathObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** A dense movie can exceed the generic object-layer budget. Keep measured points
 * independently so that a later export can sample frames before limiting marks. */
final class SpotMovie {
    private static Path file(Path folder,String entry){
        return folder.resolve("positions-"+UUID.nameUUIDFromBytes(entry.getBytes(StandardCharsets.UTF_8))+".bin.gz");
    }

    static void save(Path folder,String entry,Collection<PathObject> objects,String prefix,boolean tracking)throws IOException{
        try(var out=new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(file(folder,entry)))))){
            for(var obj:objects){
                if(!WorkflowSpots.owned(obj,prefix)||WorkflowSpots.trail(obj))continue;
                int id=tracking?(int)obj.getMeasurementList().get(WorkflowSpots.ID):0;
                if(tracking&&id<1)continue;
                var roi=obj.getROI();
                out.writeInt(roi.getT());out.writeInt((int)roi.getCentroidX());out.writeInt((int)roi.getCentroidY());out.writeInt(id);
            }
            out.writeInt(-1);
        }
    }

    record Point(int t,double x,double y,int id){}
    static boolean attach(Path folder,String entry,Workflow.Step step,AnimationFrames.Series series,
                          Map<String,Object> slide,List<String> warnings)throws IOException{
        var file=file(folder,entry);
        if(!AnimationRun.regular(file))return false;
        boolean tracking=step.kind()==Workflow.Kind.SPOT_TRACKING;
        int history=tracking?Math.min(10,WorkflowSpots.settings(step.settings(),true).get("trail").getAsInt()):0;
        var visible=new BitSet();
        for(int t:series.t())visible.set(Math.max(0,t-history),t+1);
        var ids=new BitSet();
        var points=new ArrayList<Point>();
        var marks=new ArrayList<AnimationRecord.Mark>();
        int count=0;
        boolean truncated=false;
        try(var in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file))))){
            for(int t;(t=in.readInt())!=-1;){
                int x=in.readInt(),y=in.readInt(),id=in.readInt();
                if(++count>10000000||t<0||t>=series.times()||x<0||x>=series.width()||y<0||y>=series.height()||
                        id<0||id>10000000||tracking!=(id>0))throw new IOException("Invalid spot replay position.");
                if(tracking)ids.set(id);
                if(!visible.get(t))continue;
                if(tracking){
                    if(points.size()<90000)points.add(new Point(t,x+.5,y+.5,id));
                    else truncated=true;
                }else if(marks.size()<40000)marks.add(new AnimationRecord.Mark(t,0,x+.5,y+.5,"","#51e9ff"));
                else truncated=true;
            }
        }
        if(truncated)warnings.add(step.kind().label+" · marker limit reached. Export fewer frames.");
        if(tracking){
            points.sort(Comparator.comparingInt(Point::t));
            slide.put("tracks",Map.of("points",points,"paths",ids.cardinality()));
        }else slide.put("layer",new AnimationRecord.Layer(count,marks,Map.of("Spot",count),Map.of(),Map.of()));
        return true;
    }
    private SpotMovie(){}
}
