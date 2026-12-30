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
    private record Picture(Request request,byte[] jpeg,List<MeasurementPreview.Row> rows) {}
    private final Set<String> previous=new HashSet<>();
    private final Map<String,Integer> liveIndex=new HashMap<>();
    private final Map<String,Frame> frames=new LinkedHashMap<>();
    private final Set<String> enabled=new HashSet<>();
    private final Map<String,java.util.List<StepPreview.Chart>> charts=new HashMap<>();
    private final Map<String,Integer> plotIndex=new HashMap<>();
    private final Map<String,Request> current=new HashMap<>();
    private final Map<String,Picture> pictures=new HashMap<>();
    private final Map<String,Request> pending=new LinkedHashMap<>();
    private final String token=UUID.randomUUID().toString();
    private final Runnable changed;
    private final Workflow graph;
    private boolean working,closed,follow=true;
    private long serial;
    private long lastFollow;
    private String selectedId;
    private int selectedIndex;
    private final AtomicBoolean queued=new AtomicBoolean();

    PreviewSeries(Workflow workflow,Runnable changed) {
        this.changed=changed;
        this.graph=workflow;
        workflow.editor().boxes().forEach((id,box)->{if(box.preview())enabled.add(id);});
    }

    synchronized void save(java.nio.file.Path folder) {
        var index=new LinkedHashMap<String,Object>();
        frames.forEach((id,f)->{
            if(!previous.contains(id) && !f.input && f.archive==null && !f.entries.isEmpty())
                index.put(id,f.entries.stream().map(e->List.of(e.getID(),e.getImageName())).toList());
        });
        if(index.isEmpty())return;
        try {
            java.nio.file.Files.writeString(folder.resolve("preview-entries.json"),Workflow.JSON.toJson(index));
        }catch(java.io.IOException ex){
            org.slf4j.LoggerFactory.getLogger(PreviewSeries.class).warn("Cannot persist preview index",ex);
        }
    }

    // Pin the last completed display for inactive cards. These are never execution inputs.
    synchronized void carryTo(PreviewSeries next,Workflow editor){
        next.selectedId=selectedId;
        next.selectedIndex=selectedIndex;
        next.follow=follow;
        for(var step:editor.steps()){
            String id=step.id();
            var box=editor.editor().boxes().get(id);
            if(box==null || !box.preview())continue;
            next.enabled.add(id);
            var pic=pictures.get(id);
            if(pic==null || pic.request.frame.input || pic.request.frame.step.kind()!=step.kind())continue;
            next.previous.add(id);
            next.frames.put(id,pic.request.frame);
            next.current.put(id,pic.request);
            next.pictures.put(id,pic);
            next.serial=Math.max(next.serial,pic.request.serial);
            if(charts.containsKey(id))next.charts.put(id,charts.get(id));
            if(plotIndex.containsKey(id))next.plotIndex.put(id,plotIndex.get(id));
        }
    }

    private synchronized void copyFrame(Workflow.Step step,List<ProjectImageEntry<BufferedImage>> entries){
        var id=step.id();
        var frame=frames.get(id);
        if(previous.remove(id) && frame!=null && frame.step.settings().equals(step.settings())
                && frame.entries.equals(entries) && current.containsKey(id))return;
        set(step,entries,null,false);
    }

    synchronized void copyImagesTo(PreviewSeries next){
        carryTo(next,next.graph);
        for(var f:frames.values())if(f.archive==null&&!f.input&&!previous.contains(f.step.id()))next.copyFrame(f.step,f.entries);
    }

    synchronized void close(){
        closed=true;
        pending.clear();pictures.clear();current.clear();frames.clear();
    }

    synchronized void toggle(String id,boolean show){
        if(!show){
            enabled.remove(id);pending.remove(id);
            if(!previous.contains(id)){pictures.remove(id);current.remove(id);}
            return;
        }
        if(enabled.add(id) && frames.containsKey(id) && !previous.contains(id)) request(id);
    }

    synchronized void set(Workflow.Step step,Collection<ProjectImageEntry<BufferedImage>> entries,Path archive,boolean input){
        if(closed)return;
        if(step.kind()==Workflow.Kind.TRACKASTRA || step.kind().analysisArchive() || step.kind()==Workflow.Kind.SAVE_RESULTS){
            // A measurement connection carries entries, but these are never a plot.
            if(archive==null)return;
            entries=List.of();
            charts.remove(step.id());
            plotIndex.remove(step.id());
        }
        previous.remove(step.id());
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
        if(frame.step.kind()==Workflow.Kind.SEGMENTATION||MeasurementPreview.supports(frame.step)){
            completed.put(id,n);
        }
        followActive(frame,n-1);
    }
    private final Map<String,Integer> completed=new HashMap<>();

    synchronized void select(String id,int index){
        var frame=frames.get(id);
        if(frame==null||closed||previous.contains(id))return;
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
            followActive(live,Math.max(0,completed.getOrDefault(live.step.id(),1)-1));
        }else choose(frame,Math.clamp(index,0,frame.entries.size()-1));
    }

    private void followActive(Frame frame,int position){
        var sourceId=frame.entries.get(position).getID();
        for(var f:frames.values()){
            String id=f.step.id();
            if(previous.contains(id) || f!=frame && f.step.kind()!=Workflow.Kind.INPUT)continue;
            int index=position;
            if(f!=frame){
                index=-1;
                for(int i=0;i<f.entries.size();i++)if(sourceId.equals(f.entries.get(i).getID())){index=i;break;}
                if(index<0)continue; // No known correspondence after an image transformation.
            }
            liveIndex.put(id,index);
            if(enabled.contains(id))request(id);
        }
    }

    private void choose(Frame frame,int position){
        selectedId=frame.entries.get(position).getID();
        selectedIndex=position;
        for(var id:enabled)if(frames.containsKey(id)&&!previous.contains(id))request(id);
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
        if(follow && frame.archive==null && !frame.entries.isEmpty() && liveIndex.containsKey(id))
            index=Math.min(frame.entries.size()-1,liveIndex.get(id));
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
            List<MeasurementPreview.Row> rows=null;
            try {
                var entry=frame.entries.isEmpty()?null:frame.entries.get(request.index);
                String plot=null;
                boolean saved = frame.archive != null && (frame.step.kind()==Workflow.Kind.SAVE_RESULTS ||
                        frame.step.kind()==Workflow.Kind.EXPORT);
                if(saved || frame.step.kind()==Workflow.Kind.TRACKASTRA||frame.step.kind().analysisArchive()){
                    var list=saved ? SavedOutputPreview.read(frame.archive) : StepPreview.charts(frame.archive);
                    synchronized(this){if(current.get(id)==request&&!closed)charts.put(id,list);}
                    if(request.index<list.size())plot=list.get(request.index).path();
                }
                if(frame.step.kind().producesProjectImages() && frame.archive!=null && frame.archive.endsWith("preview.jpg")){
                    if(java.nio.file.Files.size(frame.archive)<=2_000_000)data=java.nio.file.Files.readAllBytes(frame.archive);
                }else if(MeasurementPreview.supports(frame.step)){
                    if(!input && entry!=null)rows=MeasurementPreview.read(entry,frame.step);
                }else if(entry!=null || plot!=null || frame.step.kind()==Workflow.Kind.CONFLUENCE)
                    data=StepPreview.render(entry,frame.archive,frame.step,input,plot);
            } catch(Exception|LinkageError ex){
                org.slf4j.LoggerFactory.getLogger(PreviewSeries.class).debug("Cannot preview {}",id,ex);
            }
            synchronized(this){
                if(current.get(id)!=request||closed)continue;
                pictures.put(id,new Picture(request,data,rows));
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
            if(!enabled.contains(id))continue;
            var req=entry.getValue();
            var f=req.frame;
            var pic=pictures.get(id);
            var view=new JsonObject();
            boolean plot=f.archive!=null;
            var items=charts.getOrDefault(id,List.of());
            view.addProperty("previous",previous.contains(id));
            view.addProperty("plot",plot);
            if(pic!=null && pic.request==req && pic.rows!=null){
                view.add("rows",Workflow.JSON.toJsonTree(pic.rows));
                view.addProperty("tableKey",token+"-"+req.serial);
            }
            if (plot && req.index < items.size() && items.get(req.index).path() == null)
                view.addProperty("notice", items.get(req.index).title());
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
