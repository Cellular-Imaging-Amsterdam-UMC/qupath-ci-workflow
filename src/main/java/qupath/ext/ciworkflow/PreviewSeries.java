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
    private record Request(Frame frame,int index,long serial,StepPreview.PlotSize size) {}
    private record Picture(Request request,byte[] bytes,List<MeasurementPreview.Row> rows,String error,SpotFrames movie) {
        void release(){if(movie!=null)movie.close();}
    }
    private record Page(Path archive,String path,StepPreview.PlotSize size){}
    // At most four compressed plots of up to 2 MB each. Never retain decoded figures.
    private final Map<Page,byte[]> cache=new LinkedHashMap<>(8,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<Page,byte[]> e){return size()>4;}
    };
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
    private record MovieKey(String detector,String entry,int count){}
    private final Map<MovieKey,SpotTimeline> timelines=new HashMap<>();
    private final Map<String,String> detectorIds=new HashMap<>();

    synchronized SpotTimeline timeline(String id,String entry,SpotFrames movie){
        if(closed)return new SpotTimeline(movie.count,movie.initial);
        var key=new MovieKey(detectorIds.getOrDefault(id,id),entry,movie.count);
        return timelines.computeIfAbsent(key,k->new SpotTimeline(movie.count,movie.initial));
    }

    synchronized void transport(String token,String action,long value){
        for(var clock:timelines.values())if(clock.state().id().equals(token)){
            switch(action){
                case "play" -> clock.play();
                case "pause" -> clock.pause();
                case "seek" -> clock.seek((int)value);
                case "painted" -> clock.painted(value);
            }
            return;
        }
    }
    private boolean working,closed,follow=true;
    private long serial;
    private long lastFollow;
    private String selectedId;
    private int selectedIndex;
    private final AtomicBoolean queued=new AtomicBoolean();

    PreviewSeries(Workflow workflow,Runnable changed) {
        this.changed=changed;
        for(var link:workflow.links()){
            if(workflow.step(link.target()).kind()==Workflow.Kind.SPOT_TRACKING
                    && workflow.step(link.source()).kind()==Workflow.Kind.SPOT_DETECTION)
                detectorIds.put(link.target(),link.source());
        }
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

    synchronized void close(){
        closed=true;
        timelines.values().forEach(t->t.canvas(null));
        timelines.clear();
        pictures.values().forEach(Picture::release);
        pending.clear();pictures.clear();current.clear();frames.clear();cache.clear();charts.clear();plotIndex.clear();
    }

    synchronized void toggle(String id,boolean show){
        if(!show){
            enabled.remove(id);pending.remove(id);
            var old=pictures.remove(id);
            if(old!=null)old.release();
            current.remove(id);
            return;
        }
        if(enabled.add(id) && frames.containsKey(id)) request(id);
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

    synchronized ProjectImageEntry<BufferedImage> displayedEntry(String id){
        var request=current.get(id);
        if(request==null || request.frame.input || request.frame.entries.isEmpty())return null;
        return request.frame.entries.get(request.index);
    }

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
            followActive(live,Math.max(0,completed.getOrDefault(live.step.id(),1)-1));
        }else choose(frame,Math.clamp(index,0,frame.entries.size()-1));
    }

    private void followActive(Frame frame,int position){
        var sourceId=frame.entries.get(position).getID();
        for(var f:frames.values()){
            String id=f.step.id();
            if(f!=frame && f.step.kind()!=Workflow.Kind.INPUT)continue;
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
        for(var id:enabled)if(frames.containsKey(id))request(id);
    }

    synchronized void fitPlot(String id,int width,int height) {
        var old=current.get(id);
        if(closed || old==null || old.frame.archive==null || !enabled.contains(id))return;
        var items=charts.get(id);
        if(items==null || old.index>=items.size() || items.get(old.index).path()==null)return;
        var size=new StepPreview.PlotSize(width,height);
        if(!size.equals(old.size))request(id,size);
    }

    private void request(String id){
        var old=current.get(id);
        request(id,old==null ? StepPreview.PlotSize.DEFAULT : old.size);
    }

    private void request(String id,StepPreview.PlotSize size){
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
        if(old!=null && old.frame==frame && old.index==index && old.size.equals(size) && !frame.input &&
                (pictures.get(id)==null || pictures.get(id).error==null))return;
        var req=new Request(frame,index,++serial,size);
        current.put(id,req);
        pending.put(id,req);
        if(!working&&!closed){working=true;Thread.ofVirtual().name("ci-workflow-previews").start(this::render);}
    }

    private void render(){
        try{
            drain();
        }finally{
            synchronized(this){
                working=false;
                if(!closed && !pending.isEmpty()){
                    working=true;
                    Thread.ofVirtual().name("ci-workflow-previews").start(this::render);
                }
            }
        }
    }

    private void drain(){
        while(true){
            Request request;String id;boolean input;
            synchronized(this){
                if(pending.isEmpty()||closed)return;
                id=pending.keySet().iterator().next();
                request=pending.remove(id);
                input=request.frame.input && request.index>=completed.getOrDefault(id,0);
            }
            var frame=request.frame;
            if(frame.archive!=null){
                // During rapid navigation decode only the latest requested page.
                java.util.concurrent.locks.LockSupport.parkNanos(65_000_000L);
                synchronized(this){if(closed || current.get(id)!=request)continue;}
            }
            String error=null;
            byte[] data=null;
            SpotFrames movie=null;
            List<MeasurementPreview.Row> rows=null;
            try {
                var entry=frame.entries.isEmpty()?null:frame.entries.get(request.index);
                String plot=null;
                boolean saved = frame.archive != null && (frame.step.kind()==Workflow.Kind.SAVE_RESULTS ||
                        frame.step.kind()==Workflow.Kind.EXPORT);
                if(saved || frame.step.kind()==Workflow.Kind.TRACKASTRA||frame.step.kind().analysisArchive()){
                    List<StepPreview.Chart> list;
                    synchronized(this){list=charts.get(id);}
                    if(list==null)list=saved?SavedOutputPreview.read(frame.archive):StepPreview.charts(frame.archive);
                    synchronized(this){
                        if(closed || current.get(id)!=request)continue;
                        charts.put(id,list);
                        if(request.index<list.size())plot=list.get(request.index).path();
                        if(plot!=null)data=cache.get(new Page(frame.archive,plot,request.size));
                    }
                }
                if(frame.step.kind().producesProjectImages() && frame.archive!=null && frame.archive.endsWith("preview.jpg")){
                    if(java.nio.file.Files.size(frame.archive)<=2_000_000)data=java.nio.file.Files.readAllBytes(frame.archive);
                }else if(MeasurementPreview.supports(frame.step)){
                    if(!input && entry!=null)rows=MeasurementPreview.read(entry,frame.step);
                }else if(data==null && (entry!=null || plot!=null || frame.step.kind()==Workflow.Kind.CONFLUENCE)){
                    if(!input && entry!=null && frame.archive==null && SpotFrames.supports(frame.step)){
                        movie=SpotFrames.saved(entry,frame.step);
                        data=movie.read(movie.initial).bytes();
                    }else data=StepPreview.render(entry,frame.archive,frame.step,input,plot,request.size);
                    if(plot!=null && data!=null && data.length<=2_000_000){
                        synchronized(this){if(!closed)cache.put(new Page(frame.archive,plot,request.size),data);}
                    }
                    if(plot!=null && data==null)error="The selected plot could not be decoded.";
                }
            } catch(Exception|LinkageError ex){
                error=Objects.toString(ex.getMessage(),ex.getClass().getSimpleName());
                org.slf4j.LoggerFactory.getLogger(PreviewSeries.class).warn("Cannot preview {}",id,ex);
            }
            synchronized(this){
                if(current.get(id)!=request||closed||error!=null){
                    if(movie!=null)movie.close();
                    movie=null;
                    if(current.get(id)!=request||closed)continue;
                }
                var old=pictures.put(id,new Picture(request,data,rows,error,movie));
                if(old!=null)old.release();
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
        var movies=new HashMap<String,SpotFrames>();
        var visible=new LinkedHashSet<SpotTimeline>();
        for(var entry:current.entrySet()){
            var id=entry.getKey();
            if(!enabled.contains(id))continue;
            var req=entry.getValue();
            var f=req.frame;
            var pic=pictures.get(id);
            var view=new JsonObject();
            boolean plot=f.archive!=null;
            var items=charts.getOrDefault(id,List.of());
            view.addProperty("plot",plot);
            if(pic!=null && pic.request==req && pic.rows!=null){
                view.add("rows",Workflow.JSON.toJsonTree(pic.rows));
                view.addProperty("tableKey",token+"-"+req.serial);
            }
            if(pic!=null && pic.request==req && pic.error!=null)
                view.addProperty("previewError",pic.error.substring(0,Math.min(800,pic.error.length())));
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
            // While refining a resize keep this exact plot mounted, never the previous page or run.
            if(pic!=null && pic.bytes!=null && (pic.request==req ||
                    plot && pic.request.frame==f && pic.request.index==req.index)){
                var key=token+"-"+pic.request.serial;
                buffers.put(key,pic.bytes);
                if(pic.movie!=null){
                    view.addProperty("timepoints",pic.movie.count);
                    view.addProperty("timepoint",pic.movie.initial);
                    if(pic.movie.count>1){
                        movies.put(key,pic.movie);
                        var timeline=timeline(id,f.entries.get(req.index).getID(),pic.movie);
                        visible.add(timeline);
                        view.addProperty("timeline",timeline.state().id());
                    }
                }
                view.addProperty("url","preview/"+key);
                if(plot && req.index<items.size() && items.get(req.index).path()!=null){
                    view.addProperty("plotWidth",req.size.width());
                    view.addProperty("plotHeight",req.size.height());
                }
            }
            urls.add(id,view);
        }
        for(var clock:timelines.values())clock.canvas(visible.contains(clock)?endpoint::signalSpots:null);
        timelines.values().removeIf(SpotTimeline::unused);
        endpoint.previews(buffers,movies,visible);
        return urls;
    }
}
