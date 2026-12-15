package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Keep references in routing order, never one bitmap per plate field. */
final class PreviewSeries {
    private record Frame(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> entries,Path archive,boolean input) {}
    private record Request(Frame frame,int index,long serial) {}
    private record Picture(Request request,byte[] jpeg) {}
    private final Map<String,Frame> frames=new LinkedHashMap<>();
    private final Set<String> enabled=new HashSet<>();
    private final Map<String,java.util.List<StepPreview.Chart>> charts=new HashMap<>();
    private final Map<String,Integer> plotIndex=new HashMap<>();
    private final Map<String,Request> current=new HashMap<>();
    private final Map<String,Picture> pictures=new HashMap<>();
    private final Map<String,Request> pending=new LinkedHashMap<>();
    private final String token=UUID.randomUUID().toString();
    private final Runnable changed;
    private boolean working,closed,follow=true;
    private long serial;
    private long lastFollow;
    private String selectedId;
    private int selectedIndex;
    private final AtomicBoolean queued=new AtomicBoolean();

    PreviewSeries(Workflow workflow,Runnable changed) {
        this.changed=changed;
        workflow.editor().boxes().forEach((id,box)->{if(box.preview())enabled.add(id);});
    }

    synchronized void save(java.nio.file.Path folder) {
        var index=new LinkedHashMap<String,Object>();
        frames.forEach((id,f)->{
            if(!f.input && f.archive==null && !f.entries.isEmpty())
                index.put(id,f.entries.stream().map(e->List.of(e.getID(),e.getImageName())).toList());
        });
        if(index.isEmpty())return;
        try {
            java.nio.file.Files.writeString(folder.resolve("preview-entries.json"),Workflow.JSON.toJson(index));
        }catch(java.io.IOException ex){
            org.slf4j.LoggerFactory.getLogger(PreviewSeries.class).warn("Cannot persist preview index",ex);
        }
    }

    synchronized void copyImagesTo(PreviewSeries next){
        next.selectedId=selectedId;
        next.selectedIndex=selectedIndex;
        next.follow=follow;
        for(var f:frames.values())if(f.archive==null&&!f.input)next.set(f.step,f.entries,null,false);
    }

    synchronized void close(){
        closed=true;
        pending.clear();pictures.clear();current.clear();frames.clear();
    }

    synchronized void toggle(String id,boolean show){
        if(!show){enabled.remove(id);pending.remove(id);pictures.remove(id);current.remove(id);return;}
        enabled.add(id);
        if(frames.containsKey(id)) request(id);
    }

    synchronized void set(Workflow.Step step,Collection<ProjectImageEntry<BufferedImage>> entries,Path archive,boolean input){
        if(closed)return;
        if(step.kind()==Workflow.Kind.INTERACTIVE_ANALYSIS || step.kind()==Workflow.Kind.ANALYSIS){
            // A measurement connection carries entries, but these are never a plot.
            if(archive==null)return;
            entries=List.of();
            charts.remove(step.id());
            plotIndex.remove(step.id());
        }
        var frame=new Frame(step,List.copyOf(entries),archive,input);
        frames.put(step.id(),frame);
        if(enabled.contains(step.id()))request(step.id());
    }

    synchronized void progress(String id,double fraction){
        if(!follow||closed||fraction<=0||fraction>1)return;
        var frame=frames.get(id);
        if(frame==null||!frame.input||frame.entries.size()<2||enabled.isEmpty())return;
        int n=(int)Math.round(fraction*frame.entries.size());
        if(n<1||Math.abs(n-fraction*frame.entries.size())>0.00001)return;
        long now=System.nanoTime();
        if(n<frame.entries.size()&&now-lastFollow<800_000_000L)return;
        lastFollow=now;
        if(frame.step.kind()==Workflow.Kind.SEGMENTATION||frame.step.kind()==Workflow.Kind.EXTRA_MEASUREMENTS){
            completed.put(id,n);
        }
        choose(frame,n-1);
    }
    private final Map<String,Integer> completed=new HashMap<>();

    synchronized void select(String id,int index){
        var frame=frames.get(id);
        if(frame==null||closed)return;
        if(frame.archive!=null){
            var list=charts.get(id);
            if(list!=null && !list.isEmpty()){
                plotIndex.put(id,Math.clamp(index,0,list.size()-1));
                request(id);
            }
            return;
        }
        if(frame.entries.isEmpty())return;
        follow=index<0;
        if(follow){
            var live=frames.values().stream().filter(f->f.input&&!f.entries.isEmpty()).findFirst().orElse(frame);
            choose(live,Math.max(0,completed.getOrDefault(live.step.id(),1)-1));
        }else choose(frame,Math.clamp(index,0,frame.entries.size()-1));
    }

    private void choose(Frame frame,int position){
        selectedId=frame.entries.get(position).getID();
        selectedIndex=position;
        for(var id:enabled)if(frames.containsKey(id))request(id);
    }

    private void request(String id){
        var frame=frames.get(id);
        int index=plotIndex.getOrDefault(id,0);
        if(frame.archive==null && !frame.entries.isEmpty()){
            index=Math.min(selectedIndex,frame.entries.size()-1);
            if(selectedId!=null&&!selectedId.equals(frame.entries.get(index).getID())){
                for(int i=0;i<frame.entries.size();i++)if(selectedId.equals(frame.entries.get(i).getID())){index=i;break;}
            }
        }
        var old=current.get(id);
        if(old!=null && old.frame==frame && old.index==index && !frame.input)return;
        var req=new Request(frame,index,++serial);
        current.put(id,req);
        pending.put(id,req);
        if(!working&&!closed){working=true;Thread.ofVirtual().name("ci-workflow-previews").start(this::render);}
    }

    private void render(){
        while(true){
            Request request;String id;boolean input;
            synchronized(this){
                if(pending.isEmpty()||closed){working=false;return;}
                id=pending.keySet().iterator().next();
                request=pending.remove(id);
                input=request.frame.input && request.index>=completed.getOrDefault(id,0);
            }
            var frame=request.frame;
            byte[] data=null;
            try {
                var entry=frame.entries.isEmpty()?null:frame.entries.get(request.index);
                String plot=null;
                if(frame.step.kind()==Workflow.Kind.INTERACTIVE_ANALYSIS||frame.step.kind()==Workflow.Kind.ANALYSIS){
                    var list=StepPreview.charts(frame.archive);
                    synchronized(this){if(current.get(id)==request&&!closed)charts.put(id,list);}
                    if(request.index<list.size())plot=list.get(request.index).path();
                }
                if(entry!=null || plot!=null || frame.step.kind()==Workflow.Kind.CONFLUENCE)
                    data=StepPreview.render(entry,frame.archive,frame.step,input,plot);
            } catch(Exception|LinkageError ex){
                org.slf4j.LoggerFactory.getLogger(PreviewSeries.class).debug("Cannot preview {}",id,ex);
            }
            synchronized(this){
                if(current.get(id)!=request||closed)continue;
                pictures.put(id,new Picture(request,data));
            }
            if(queued.compareAndSet(false,true)) javafx.application.Platform.runLater(()->{
                queued.set(false);
                synchronized(this){if(closed)return;}
                changed.run();
            });
        }
    }

    synchronized JsonObject snapshot(GraphEndpoint endpoint){
        var urls=new JsonObject();
        var buffers=new HashMap<String,byte[]>();
        for(var entry:current.entrySet()){
            var id=entry.getKey();
            var req=entry.getValue();
            var f=req.frame;
            var pic=pictures.get(id);
            var view=new JsonObject();
            boolean plot=f.archive!=null;
            var items=charts.getOrDefault(id,List.of());
            view.addProperty("plot",plot);
            view.addProperty("count",plot?items.size():f.entries.size());
            view.addProperty("index",req.index);
            view.addProperty("name",plot?(req.index<items.size()?items.get(req.index).title():"Analysis plot"):f.entries.isEmpty()?"":f.entries.get(req.index).getImageName());
            var channel=StepPreview.channel(f.step);
            if(channel!=null)view.addProperty("channel",channel);
            view.addProperty("follow",follow);
            view.addProperty("input",f.input&&req.index>=completed.getOrDefault(id,0));
            view.addProperty("loading",pic==null||pic.request!=req);
            if(pic!=null&&pic.request==req&&pic.jpeg!=null){
                var key=token+"-"+req.serial;
                buffers.put(key,pic.jpeg);
                view.addProperty("url","preview/"+key);
            }
            urls.add(id,view);
        }
        endpoint.previews(buffers);
        return urls;
    }
}
