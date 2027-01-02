package qupath.ext.ciworkflow;

import com.google.gson.JsonParseException;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.zip.GZIPOutputStream;
import java.util.function.*;
import static qupath.ext.ciworkflow.Workflow.*;
import static qupath.ext.ciworkflow.AnimationRecord.*;

/** Builds a standalone presentation from one immutable run definition, never invoking its scripts. */
final class AnimationExport {
    record Options(String title,String credit,int size,int limit,boolean results,boolean tables,
                   Map<String,String> scripts,boolean includePlate,int fieldsPerWell,int extraSize,boolean includeGroups) {
        Options(String title,String credit,int size,int limit,boolean results,boolean tables,
                Map<String,String> scripts,boolean includePlate,int fieldsPerWell,int extraSize) {
            this(title,credit,size,limit,results,tables,scripts,includePlate,fieldsPerWell,extraSize,false);
        }
        Options(String title,String credit,int size,int limit,boolean results,boolean tables,
                Map<String,String> scripts,boolean includePlate,int fieldsPerWell){
            this(title,credit,size,limit,results,tables,scripts,includePlate,fieldsPerWell,0);
        }
        Options(String title,String credit,int size,int limit,boolean results,boolean tables,
                Map<String,String> scripts,boolean includePlate){
            this(title,credit,size,limit,results,tables,scripts,includePlate,1);
        }
        Options(String title,String credit,int size,int limit,boolean results,boolean tables,Map<String,String> scripts){
            this(title,credit,size,limit,results,tables,scripts,true);
        }
        Options {
            if(extraSize!=0 && (extraSize<256 || extraSize>2048))
                throw new IllegalArgumentException("Invalid extra field resolution.");
            if(fieldsPerWell<1)throw new IllegalArgumentException("Select at least one field per well.");
            if(size<256||size>2048||limit<1||limit>360)throw new IllegalArgumentException("Invalid display limits.");
            scripts=Map.copyOf(scripts);
        }
    }
    record Report(int steps,int slides,int media,List<String> warnings){}
    record Node(String id,String name,String category,List<String> parents,List<Link> incoming){}
    private AnimationCohort cohort;
    private Node node(Step step,List<String> parents){
        return new Node(step.id(),step.kind().label,step.bypass()?"bypass":step.kind().category(),parents,
            run.graph.links().stream().filter(l->l.target().equals(step.id())).toList());
    }
    private AnimationPlate plate;
    private long projectedReplays;
    private int sampledFields;
    record Estimate(long htmlBytes,long mediaBytes,int sampledFields){
        boolean overBudget(){return mediaBytes>AnimationFrames.MEDIA_LIMIT;}
    }
    static String fileSize(long bytes){
        return bytes>=1_000_000_000?String.format(Locale.ROOT,"%.2f GB",bytes/1e9):
                bytes>=1_000_000?String.format(Locale.ROOT,"%.1f MB",bytes/1e6):
                String.format(Locale.ROOT,"%.0f kB",bytes/1e3);
    }
    private final AnimationRun run;
    private final AnimationRun.Input input;
    private final Options options;
    private final Consumer<String> status;
    private final AnimationFrames pool;
    private final BooleanSupplier cancelled;
    private final AnimationResults results;
    private final List<Map<String,Object>> scenes=new ArrayList<>();
    private final List<Node> nodes=new ArrayList<>();
    private final Map<String,List<Ref>> routed=new HashMap<>();
    private final Map<String,AnimationFrames.Series> shown=new HashMap<>();
    private final List<String> warnings=new ArrayList<>();

    AnimationExport(AnimationRun run,AnimationRun.Input input,Options options,BooleanSupplier cancelled,Consumer<String> status){
        this.run=run;this.input=input;this.options=options;this.status=status;this.cancelled=cancelled;
        if(!run.inputs.contains(input))throw new IllegalArgumentException("Choose a recorded input.");
        pool=new AnimationFrames(run,options.size,options.limit,()->{
            if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new CancellationException();
        },status);
        results=new AnimationResults(pool,options.limit,options.tables);
    }

    static Map<String,String> scripts(Workflow graph){
        var scripts=new LinkedHashMap<String,String>();
        for(var s:graph.steps())if(!s.bypass()&&(s.kind()==Kind.ANALYSIS||s.kind()==Kind.GROOVY)){
            String source=value(s,"script","");
            var lines=new ArrayList<String>();
            if(s.kind()==Kind.GROOVY){
                lines.add("For each routed image");
                if(source.contains("readRegion"))lines.add("Read pixel regions from the image");
                if(source.contains("accumulate(")&&source.contains("Frame index"))lines.add("Accumulate signal by frame across optical sections");
                if(source.contains("getMeasurementList")||source.contains("measurementList"))lines.add("Read or update object measurements");
                if(source.contains("setPathClass"))lines.add("Apply object classifications");
                if(source.contains("addObject"))lines.add("Add objects to the hierarchy");
            }else{
                if(source.contains("link_tracks") && source.contains("link_counts")){
                    lines.add("Read frame counts and tracking coordinates");
                    if(source.contains("counts.Objects.sum()"))lines.add("Check observations against the sum of counts");
                    if(source.contains("Median speed"))lines.add("Group valid speeds by frame → median speed");
                    if(source.contains("Track ID"))lines.add("Group positions by track ID → paths");
                }else if(source.contains("Frame index"))lines.add("Read measurements and order them by frame");
                else lines.add("Read the connected workflow inputs");
                if(source.contains("threshold_otsu("))lines.add("Estimate the intensity cutoff with Otsu’s method");
                if(source.contains("Counter(")&&source.contains("Classification"))lines.add("Count objects in each class");
                if(source.contains("cKDTree("))lines.add("Look up nearby points in the image");
                if(source.contains("groupby(")&&!source.contains("link_tracks"))lines.add("Group records and calculate summaries");
                if(source.contains(".corr(") && (!source.contains("coverage_confluence_fields") ||
                        graph.links().stream().anyMatch(link->link.target().equals(s.id()) && graph.step(link.source()).kind()==Kind.CONFLUENCE)))
                    lines.add("Compare related measurements by correlation");
                if(source.contains("qupath_image"))lines.add("Prepare the image and object overlay");
                if(source.contains("savefig("))lines.add(source.contains("to_csv(")?"Render plots and write tables":"Render figures");
                else if(source.contains("to_csv("))lines.add("Write result tables");
                if(source.contains("shutil.copyfile") && source.contains("movies"))lines.add("Include any incoming movies");
                if(lines.size()==1)lines.add("Collect the analysis outputs");
            }
            scripts.put(s.id(),String.join("\n",lines));
        }
        return scripts;
    }
    private static String value(Step s,String key,String fallback){
        var v=s.settings().get(key);
        return v==null||!v.isJsonPrimitive()?fallback:v.getAsString();
    }

    static String description(Step s){
        return switch(s.kind()){
            case INPUT -> "The selected project image supplies the source pixels for this run.";
            case HCS_PLATE -> "One field from a plate selection. The following steps show its path through the workflow.";
            case IMAGE_CHECK -> "Check the selected quality criteria before processing the image.";
            case CALIBRATION -> "Set the physical scale for subsequent measurements.";
            case DRIFT_CORRECTION -> "Correct "+value(s,"mode","XY")+" drift in all channels from a common reference.";
            case SPOT_DETECTION -> "Detect local peaks and check their signal against the surrounding background.";
            case SPOT_TRACKING -> "Link spot positions over time and measure signal and apparent width.";
            case MEASURE_FRAMES -> "Measure time points and channels on the original intensity scale.";
            case COMPARE_SEGMENTATIONS -> "Match objects from two segmentation branches by their overlap.";
            case TRACK_ANALYSIS -> "Summarize motion, persistence and trajectories over time.";
            case PLATE_ANALYSIS -> "Compare wells to the reference controls and flag potential outliers.";
            case IMAGE_PREPARATION -> "Prepare channels and regions for the next step. Z projection: "+value(s,"projection","None")+".";
            case DENOISE -> "Reduce noise with "+value(s,"model","Noise2Noise FMD").replace('_',' ')+" at "+value(s,"strength","100")+"% strength.";
            case DECONVOLVE -> "Correct optical blur using the microscope settings and the point spread function. Iterations: "+value(s,"iterations","automatic")+".";
            case UNMIX -> "Separate overlapping channel signals using "+value(s,"method","the selected method").toLowerCase(Locale.ROOT)+" correction.";
            case SEGMENTATION -> "Locate objects with "+value(s,"engine","the configured model").replace('_',' ')+
                    (StepPreview.channel(s)==null?"":" on "+StepPreview.channel(s))+".";
            case CHANNEL_THRESHOLD -> "Threshold "+value(s,"channel","one channel")+" with "+value(s,"method","OTSU")+" and outline connected regions.";
            case WATERSHED -> "Find nuclei with the QuPath watershed detector on the first image plane.";
            case PIXELS -> "Classify pixels and create "+(Boolean.parseBoolean(value(s,"detections","false"))?"detections":"annotations")+" from connected regions.";
            case OBJECT_CLASSIFIER -> "Apply the saved classifier to measured objects. Colours indicate object classes.";
            case MEASURE_OBJECTS -> "Measure "+(Boolean.parseBoolean(value(s,"shape","true"))?
                    Boolean.parseBoolean(value(s,"intensity","true"))?"shape and channel intensity":"shape":"channel intensity")+" on the existing objects.";
            case EXTRA_MEASUREMENTS -> s.settings().has("assignment")&&s.settings().get("assignment").isJsonObject()
                    && s.settings().getAsJsonObject("assignment").has("enabled") && s.settings().getAsJsonObject("assignment").get("enabled").getAsBoolean()
                    ?"Assign detections to target objects and record counts and positivity.":"Add the selected features to the object measurements.";
            case FILTER_OBJECTS -> "Apply the saved "+value(s,"action","filter").toLowerCase(Locale.ROOT)+
                    " rule to "+value(s,"objectType","objects").toLowerCase(Locale.ROOT)+". The overlay shows the resulting selection.";
            case CONFLUENCE -> "Estimate the fraction of the field covered by cells.";
            case TRACKASTRA -> "Link detections across frames using "+value(s,"model","Trackastra")+". Each trail follows the same track ID.";
            case HCS_PLATE_QUALITY -> "Review acquisition and coverage across wells and fields.";
            case ANALYSIS -> "Summarise the routed data with the saved analysis script.";
            case INTERACTIVE_ANALYSIS -> "Visualise the measurements with the saved plot settings.";
            case GROOVY -> "Apply a QuPath script to the image and its objects.";
            case EXPORT -> "Export the selected images, labels and measurement tables to the run folder.";
            case SAVE_RESULTS -> "Save the selected analysis results and optional report.";
            case OMERO_RESULTS -> "Publish selected results to OMERO. Playback makes no network requests.";
        };
    }

    private Map<String,Object> slide(Step s,String type,String title,String body){
        var m=new LinkedHashMap<String,Object>();
        m.put("step",s.id());m.put("type",type);m.put("title",title);m.put("body",body);
        scenes.add(m);return m;
    }
    private void image(Step step,Ref ref,List<String> parents)throws Exception{
        var series=pool.load(ref,StepPreview.channel(step),step.kind()==Kind.WATERSHED);
        var slide=slide(step,"image",step.kind().label,description(step));
        slide.put("series",series);
        if(step.kind()==Kind.MEASURE_OBJECTS||step.kind()==Kind.EXTRA_MEASUREMENTS)
            slide.put("showMeasures",options.tables());
        if(step.kind()==Kind.CALIBRATION){
            var scale=new TreeMap<String,Double>();
            for(var key:List.of("x","y","z","time")){
                var v=step.settings().get(key);
                if(v!=null&&v.isJsonPrimitive()&&v.getAsJsonPrimitive().isNumber())scale.put(key,v.getAsDouble());
            }
            slide.put("scale",scale);
        }
        if(options.tables())try{
            AnimationInsights.attach(run,step,ref,slide,series);
        }catch(IOException|RuntimeException e){warnings.add(step.kind().label+" · measurement details unavailable");}
        if(step.kind().producesProjectImages()&&parents.size()==1){
            var before=shown.get(parents.getFirst());
            if(before!=null && before.width()==series.width()&&before.height()==series.height()
                    &&before.t().equals(series.t())&&before.z().equals(series.z()))slide.put("before",before.frames());
        }
        shown.put(step.id(),series);
        if(step.kind()==Kind.SEGMENTATION){
            var model=value(step,"model","").replace('\\','/');
            if(!model.isBlank() && !model.contains(":"))slide.put("model",model.substring(model.lastIndexOf('/')+1));
            else if(model.matches("^[A-Za-z]:/.*"))slide.put("model",model.substring(model.lastIndexOf('/')+1));
        }
        if(!hasLayer(step))return;
        if(step.kind()==Kind.MEASURE_FRAMES)return;
        if((step.kind()==Kind.SPOT_DETECTION || step.kind()==Kind.SPOT_TRACKING)
                && SpotMovie.attach(run.run.resolve(step.id()),ref.id(),step,series,slide,warnings))return;
        Layer layer=run.overlay(ref);
        if(layer==null && !run.compact && run.entry(ref)!=null && run.entry(ref).hasImageData()){
            layer=AnimationRecord.layer(run.entry(ref),step);
            slide.put("reconstructed",true);
            if(!run.legacy)warnings.add(step.kind().label+" · using current project objects");
        }
        if(layer==null)warnings.add(step.kind().label+" · no archived object layer");
        else{
            slide.put("layer",layer);
            if(layer.count()>layer.marks().size())warnings.add(step.kind().label+" · some markers omitted");
            if(step.kind()==Kind.EXTRA_MEASUREMENTS){
                var layerSamples=layer.samples();
                layer.means().entrySet().stream().filter(e->e.getKey().endsWith(": Positive"))
                        .findFirst().ifPresent(e->{
                            slide.put("positive",e.getValue());
                            if(layerSamples!=null && layerSamples.containsKey(e.getKey()))
                                slide.put("targets",layerSamples.get(e.getKey()));
                        });
            }
        }
    }

    private void build(boolean fieldOnly)throws Exception{
        var seen=new HashSet<String>();
        for(String id:run.graph.layoutOrder()){
            pool.check.run();
            var s=run.graph.step(id);
            if(run.analysisOnly){
                if(!s.kind().analysisArchive()&&s.kind()!=Kind.SAVE_RESULTS)continue;
                if(s.kind().analysisArchive()&&WorkflowRunDirectory.archive(run.run,id)==null)continue;
            }
            if(s.kind().isSource()&&!id.equals(input.step()))continue;
            var parents=run.graph.links().stream().filter(l->l.target().equals(id)&&seen.contains(l.source())).map(Link::source).distinct().toList();
            if(!run.analysisOnly && !id.equals(input.step()) && parents.isEmpty())continue;
            var state=run.states.getOrDefault(id,"");
            if(state.equals("Skipped")||state.equals("Waiting"))continue;
            var refs=run.analysisOnly?List.<Ref>of():run.matching(s,input);
            if(!run.analysisOnly && !s.bypass() && !run.legacy && !run.refs.getOrDefault(id,List.of()).isEmpty() && refs.isEmpty())continue;
            if(!run.legacy && s.kind().producesProjectImages() && refs.isEmpty() && !s.bypass())continue;
            if(run.legacy && run.inputs.size()>1 && run.refs.containsKey(id)&&refs.isEmpty())continue;
            status.accept(s.kind().label);
            var prior=parents.stream().flatMap(k->routed.getOrDefault(k,List.of()).stream()).distinct().toList();
            if(refs.isEmpty()&&!s.kind().producesProjectImages())refs=prior;
            if(s.bypass()){
                routed.put(id,prior);
                seen.add(id);
                nodes.add(node(s,parents));
                slide(s,"note",s.kind().label,"Bypassed in this run. No processing was performed by this step.");
                continue;
            }
            if(refs.isEmpty()&&s.kind().producesProjectImages()&&run.inputs.size()>1&&!s.bypass()){
                warnings.add(s.kind().label+" · no unambiguous output for this input");
                continue;
            }
            routed.put(id,refs);seen.add(id);
            nodes.add(node(s,parents));
            if(!fieldOnly && s.kind()==Kind.HCS_PLATE && options.includePlate()){
                plate=AnimationPlate.build(run,input,pool,options.fieldsPerWell());
                if(plate==null)warnings.add("Plate overview unavailable · check field metadata.");
                else {
                    if(plate.missing()>0)warnings.add(plate.missing()+" unavailable well thumbnails");
                    slide(s,"overview","Plate overview","Choose a recorded well to explore its fields. The analysis still covers the original run.");
                    slide(s,"template","Plate template","Point to a well to inspect its assignment. Select a recorded well to explore its fields.");
                }
            }
            if(!fieldOnly && s.kind()==Kind.INPUT && options.includeGroups() && run.inputs.size()>1){
                cohort=AnimationCohort.build(run,input,pool,options.fieldsPerWell());
                slide(s,"groups","Explore the inputs","Choose an image to follow its processing. Results retain the original analysis population.");
            }
            int first=scenes.size();
            if(state.equals("Deferred")){
                slide(s,"note",s.kind().label,"Deferred. The run collected inputs for a later analysis.");continue;
            }
            if(!run.analysisOnly && nodes.getLast().incoming().stream().map(Link::source).distinct().count()>1){
                var join=slide(s,"join","Inputs to "+s.kind().label,
                        "Follow the incoming branches. Select a card to return to its source.");
                if(s.kind()==Kind.COMPARE_SEGMENTATIONS){
                    join.put("comparison",true);
                    join.put("reverse",Boolean.parseBoolean(value(s,"reverse","false")));
                    join.put("body","Compare "+(Boolean.parseBoolean(value(s,"nuclei","false"))?"nuclei":"objects")+
                            " at IoU ≥ "+value(s,"iou","0.5")+". Select a branch to inspect its detections.");
                }
            }
            if(options.scripts.containsKey(id)){
                var lines=options.scripts.get(id).lines().map(String::strip).filter(l->!l.isEmpty()).toList();
                for(int i=0;i<lines.size();i+=6){
                    var card=slide(s,"code",s.kind()==Kind.GROOVY?"QuPath script":"Analysis script",description(s));
                    card.put("lines",lines.subList(i,Math.min(i+6,lines.size())));
                }
            }
            if(s.kind().isSource() || s.kind().producesProjectImages() || hasLayer(s)
                    || s.kind()==Kind.IMAGE_CHECK||s.kind()==Kind.CALIBRATION||s.kind()==Kind.HCS_PLATE_QUALITY){
                if(refs.isEmpty()&&s.kind().producesProjectImages())warnings.add(s.kind().label+" · missing intermediate image");
                for(var ref:refs){
                    pool.check.run();
                    try{image(s,ref,parents);}
                    catch(AnimationFrames.Full|CancellationException e){throw e;}
                    catch(Exception e){
                        if(s.kind().isSource())throw new IOException("Cannot read the selected source. Check the original image location.",e);
                        warnings.add(s.kind().label+" · image or overlay unavailable");
                    }
                }
            }
            if(s.kind()==Kind.TRACKASTRA && !refs.isEmpty()){
                var ref=refs.getFirst();
                try{
                    var series=pool.load(ref,null,false);
                    var tracks=AnimationResults.tracks(run,s,ref.name(),series);
                    if(tracks!=null){
                        var trackSlide=slide(s,"image","Trajectories",description(s));
                        trackSlide.put("series",series);
                        trackSlide.put("tracks",tracks);
                    }
                }catch(AnimationFrames.Full|CancellationException e){throw e;}
                catch(Exception e){warnings.add("Track coordinates unavailable. Check the recorded results.");}
            }
            if(options.results && (!fieldOnly || s.kind()==Kind.TRACKASTRA) && switch(s.kind()){
                case TRACKASTRA, CONFLUENCE, INTERACTIVE_ANALYSIS, ANALYSIS, COMPARE_SEGMENTATIONS, TRACK_ANALYSIS, PLATE_ANALYSIS, HCS_PLATE_QUALITY -> true; default -> false;
            }){
                String name=refs.isEmpty()?input.ref().name():refs.getFirst().name();
                try{
                    var artifacts=results.read(run,s,name);
                    boolean shared=s.kind()!=Kind.TRACKASTRA;
                    if(!results.charts.isEmpty()){
                        var charts=slide(s,"chart",s.kind().label,description(s));
                        charts.put("charts",List.copyOf(results.charts));
                        charts.put("shared",shared);
                        charts.put("body",switch(s.kind()){
                            case TRACK_ANALYSIS -> "Follow the observations and motion in each frame. Change the metric to compare the recorded series.";
                            case PLATE_ANALYSIS -> "Explore recorded responses by well. Use the menu to change the measure without changing the analysed wells.";
                            case COMPARE_SEGMENTATIONS -> "Count each matched pair once. The two outer counts are objects without a partner.";
                            default -> switch(results.charts.getFirst().style()){
                                case "design" -> "Follow each field into its well mean, then its biological replicate. Each independent replicate contributes once to the condition mean.";
                                case "bars" -> "Compare groups using the recorded values. Each bar represents the unit named on the chart.";
                                case "histogram" -> "Follow the distribution from lower to higher measurement bins.";
                                default ->description(s);
                            };
                        });
                        if(!fieldOnly && run.inputs.size()==1 && s.kind()==Kind.INTERACTIVE_ANALYSIS){
                            var traces=results.charts.stream().filter(c->c.style().equals("line") && c.name().endsWith(" · min")).toList();
                            for(var scene:scenes)if(!traces.isEmpty() && parents.contains(scene.get("step"))
                                    && run.graph.step((String)scene.get("step")).kind()==Kind.MEASURE_FRAMES
                                    && scene.get("series") instanceof AnimationFrames.Series series
                                    && traces.stream().allMatch(c->c.values().size()==series.times()))
                                scene.putIfAbsent("signals",traces);
                        }
                    }
                    for(var item:artifacts.stream().sorted(Comparator.comparing(a->a.type().equals("table"))).toList()){
                        var c=slide(s,item.type(),item.title(),description(s));
                        c.put("result",item);
                        c.put("shared",(run.inputs.size()>1 || run.graph.has(Kind.HCS_PLATE)) && s.kind()!=Kind.TRACKASTRA);
                    }
                }catch(AnimationFrames.Full e){throw e;}
                catch(IOException|JsonParseException e){warnings.add(s.kind().label+" · results unreadable");}
            }
            if(first==scenes.size() || scenes.getLast().get("type").equals("join")){
                String detail=description(s);
                if(s.kind().producesProjectImages() || hasLayer(s))detail="No matching saved image is available for this step.";
                else if(!options.results && s.kind().category().equals("analysis"))detail="Analysis results excluded from this presentation.";
                var card=slide(s,"note",s.kind().label,detail);
                var actions=AnimationInsights.actions(s);
                if(!actions.isEmpty())card.put("actions",actions);
            }
        }
        if(run.analysisOnly && !options.results)throw new IOException("Include results to replay an analysis-only run.");
        if(pool.media.isEmpty() && !run.analysisOnly)
            throw new IOException("No saved images are available for this selection.");
        if(scenes.isEmpty())throw new IOException("No playable output for this selection.");
        warnings.addAll(results.warnings);
    }

    /**
     * Plain fields keep the original gzip/JSON representation. With overlays
     * the uncompressed stream is CIF2, a 32-bit big-endian JSON byte count,
     * the UTF-8 manifest and one CIL2 block per layer in scene order.
     * Each block is named and sized in the manifest, not in the page markup.
     */
    static byte[] fieldPacket(String name,List<Map<String,Object>> scenes,List<String> media)throws IOException{
        var codec=new AnimationLayers.Replay();
        var blocks=new ArrayList<byte[]>();
        var manifest=new ArrayList<Map<String,Object>>(scenes.size());
        for(var scene:scenes){
            if(scene.get("layer") instanceof Layer layer){
                int id=blocks.size()+1;
                byte[] block=codec.encode(id,layer);
                var copy=new LinkedHashMap<>(scene);
                copy.remove("layer");
                copy.put("block",List.of(id,block.length));
                manifest.add(copy);
                blocks.add(block);
            }else manifest.add(scene);
        }
        var packet=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(packet))){
            byte[] json=GSON.toJson(Map.of("input",name,"scenes",manifest,"media",media)).getBytes(StandardCharsets.UTF_8);
            if(!blocks.isEmpty()){
                out.writeInt(0x43494632); // CIF2
                out.writeInt(json.length);
            }
            out.write(json);
            for(var block:blocks)out.write(block);
        }
        return packet.toByteArray();
    }

    private static boolean canSampleFrames(List<Map<String,Object>> scenes,int limit){
        if(limit<=1)return false;
        int target=limit/2;
        for(var scene:scenes){
            if(scene.get("series") instanceof AnimationFrames.Series series
                    && Math.max(series.times(),series.planes())>target)return true;
            if(scene.get("result") instanceof AnimationResults.Item item
                    && item.type().equals("movie")&&item.total()>target)return true;
        }
        return false;
    }

    /** Compress fields separately. The player decodes a single field on demand.
     * Plots and tables from the run are included just once, in the primary sequence. */
    private Map<String,String> wellReplays()throws IOException{
        var byId=new HashMap<String,AnimationRun.Input>();
        for(var candidate:run.inputs)if(candidate.step().equals(input.step()))
            byId.put(candidate.ref().id(),candidate);
        var replays=new LinkedHashMap<String,String>();
        long available=AnimationFrames.MEDIA_LIMIT-pool.projectedBytes();
        record Choice(String key,String entryId,String label){}
        var choices=new ArrayList<Choice>();
        if(plate!=null){
            for(var w:plate.wells())for(var f:w.choices())
                if(!f.key().equals(plate.focus()))choices.add(new Choice(f.key(),f.entryId(),w.id()+" · "+f.label()));
        }else for(var m:cohort.members())if(!m.key().equals(cohort.focus()))
            choices.add(new Choice(m.key(),m.entryId(),m.label()));
        int total=choices.size()+1;
        int extras=total-1,index=0;
        int samples=pool.estimating?Math.min(extras,5):extras;
        boolean auto=options.extraSize()==0;
        // A common starting resolution avoids favouring the last wells on a large plate.
        long initialShare=available/Math.max(1,extras);
        int target=auto?options.size():options.extraSize();
        if(auto && initialShare<500_000L)
            target=Math.min(target,Math.clamp((int)(700*Math.sqrt(Math.max(0,initialShare)/500000.0)),300,480));
        long sampledBytes=0;
        int reduced=0;
        for(var field:choices){
            pool.check.run();
            int remaining=extras-index;
            int current=index++;
            if(pool.estimating){
                if(current!=AnimationFrames.sample(sampledFields,extras,samples))continue;
                sampledFields++;
            }
            var pick=byId.get(field.entryId());
            if(pick==null)continue;
            String label=field.label();
            status.accept("Preparing "+label+" · "+(index+1)+" / "+total);
            int size=target,limit=options.limit();
            long share=Math.max(0,available/remaining);
            remaining--;
            while(true){
                var config=new Options(options.title(),options.credit(),size,limit,options.results(),options.tables(),Map.of(),false);
                var other=new AnimationExport(run,pick,config,cancelled,ignored->{});
                other.pool.estimating=pool.estimating;
                try{
                    other.build(true);
                }catch(CancellationException cancelled){throw cancelled;}
                catch(AnimationFrames.Full full){
                    if(!auto)throw full;
                    if(size>256)size=Math.max(256,size*2/3);
                    else if(limit>1)limit=Math.max(1,limit/2);
                    else throw full;
                    continue;
                }catch(Exception e){
                    warnings.add(label+" · field unavailable for replay");
                    break;
                }
                var images=other.scenes.stream()
                        .filter(s->s.containsKey("series")||s.containsKey("result")||s.containsKey("charts")).toList();
                byte[] bytes=fieldPacket(pick.ref().name(),images,other.pool.media);
                boolean sample=canSampleFrames(images,limit);
                // Gzip removes most of the Base64 expansion inside this field.
                long length=bytes.length+other.pool.projectedBytes()-other.pool.bytes();
                boolean fixedOrMinimum=!auto || (size<=256 && !sample) || remaining==0;
                if(length<=share || (fixedOrMinimum && (pool.estimating || length<=available))){
                    if(pool.estimating){
                        sampledBytes+=length;
                        projectedReplays=Math.round(sampledBytes*(double)extras/sampledFields);
                        int next=sampledFields<samples?AnimationFrames.sample(sampledFields,extras,samples):extras;
                        available=AnimationFrames.MEDIA_LIMIT-pool.projectedBytes()
                                -Math.round(sampledBytes*(double)next/sampledFields);
                    }else{
                        replays.put(field.key(),Base64.getEncoder().encodeToString(bytes));
                        available-=length;
                    }
                    if(auto && (size!=options.size()||limit!=options.limit()))reduced++;
                    for(var note:other.warnings)warnings.add(label+" · "+note);
                    break;
                }
                if(!auto)throw new IOException("Replay exceeds the media limit. Choose Automatic, smaller images or fewer inputs.");
                if(sample && (other.pool.media.size()>8 || size<=480))
                    limit=Math.max(1,limit/2);
                else if(size>256)size=Math.max(256,size*2/3);
                else throw new IOException("Replay is too large. Reduce the number of images, resolution or frame limit.");
            }
        }
        if(reduced>0)warnings.add("Reduced display sampling in "+reduced+" fields to fit the offline file. Recorded contours were preserved.");
        return replays;
    }

    private Map<String,Object> presentation()throws Exception{
        build(false);
        var data=new LinkedHashMap<String,Object>();
        if(plate!=null||cohort!=null){
            if(plate!=null)data.put("plate",plate);
            else data.put("cohort",cohort);
            data.put("wellReplays",wellReplays());
        }
        data.put("title",options.title);data.put("credit",options.credit);
        data.put("date",run.run.getFileName().toString().replace('_',' '));
        data.put("input",input.ref().name());data.put("sources",run.inputs.size());
        data.put("legacy",run.legacy);data.put("analysisOnly",run.analysisOnly);
        data.put("nodes",nodes);data.put("scenes",scenes);data.put("media",pool.media);data.put("warnings",warnings);
        return data;
    }

    private static String[] template()throws IOException{
        String html;
        try(var stream=AnimationExport.class.getResourceAsStream("animation.html")){
            if(stream==null)throw new IOException("Missing animation player.");
            html=new String(stream.readAllBytes(),StandardCharsets.UTF_8);
        }
        var parts=html.split("__PRESENTATION__",-1);
        if(parts.length!=2)throw new IOException("Invalid animation template.");
        return parts;
    }

    /** Use a separate exporter so sampled frames cannot enter a real presentation. */
    Estimate estimate()throws Exception{
        var sample=new AnimationExport(run,input,options,cancelled,ignored->{});
        sample.pool.estimating=true;
        var data=sample.presentation();
        sample.pool.check.run();
        long bytes=0;
        for(var part:template())bytes+=part.getBytes(StandardCharsets.UTF_8).length;
        // Count the actual UTF-8 markup, shared results and geometry once. No temporary file.
        var counter=new OutputStream(){
            long length;
            public void write(int b){length++;}
            public void write(byte[] b,int off,int len){length+=len;}
        };
        try(var writer=new OutputStreamWriter(counter,StandardCharsets.UTF_8)){
            GSON.toJson(data,writer);
        }
        long media=sample.pool.projectedBytes()+sample.projectedReplays;
        return new Estimate(bytes+counter.length+4*((media-sample.pool.bytes()+2)/3),media,sample.sampledFields);
    }

    Report write(Path destination)throws Exception{
        if(destination.toAbsolutePath().normalize().startsWith(run.run))
            throw new IOException("Save the presentation outside its run folder so it survives run deletion.");
        if(!destination.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html"))
            throw new IOException("Select an HTML file.");
        var data=presentation();
        pool.check.run();
        status.accept("Writing offline HTML…");
        var parts=template();
        Path tmp=Files.createTempFile(destination.toAbsolutePath().getParent(),".ci-animation-",".tmp");
        try{
            try(var writer=Files.newBufferedWriter(tmp)){
                writer.write(parts[0]);
                GSON.toJson(data,writer); // HTML escaping enabled. Never interpolate JSON as markup.
                writer.write(parts[1]);
            }
            pool.check.run();
            try{Files.move(tmp,destination,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,destination,StandardCopyOption.REPLACE_EXISTING);}
        }finally{Files.deleteIfExists(tmp);}
        return new Report(nodes.size(),scenes.size(),pool.media.size(),List.copyOf(warnings));
    }
}
