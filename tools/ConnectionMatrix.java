package qupath.ext.ciworkflow;

import com.google.gson.*;
import java.util.*;
import java.util.function.*;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.lang.reflect.Modifier;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import static qupath.ext.ciworkflow.Workflow.*;

/** Offline wiring and compatibility test. No image processing or remote writes. */
public class ConnectionMatrix {
    static void require(boolean valid,String detail) {
        if (!valid) throw new AssertionError(detail);
    }
    static void expectInvalid(Runnable code) {
        try { code.run(); throw new AssertionError("Invalid graph accepted"); }
        catch (IllegalArgumentException expected) { }
    }
    static Step sample(Kind kind, String id) {
        var config=new JsonObject();
        switch(kind){
            case SEGMENTATION,PIXELS -> config.addProperty("measurements",true);
            case HCS_PLATE -> config.addProperty("importCells",true);
            case GROOVY -> config.addProperty("script","println 1");
            case FILTER_OBJECTS -> {
                config.addProperty("objectType","DETECTIONS");config.addProperty("region","ANY");
                config.addProperty("valueSource","AREA_PIXELS");config.addProperty("action","REMOVE");
                config.addProperty("minimum",1);
            }
            default -> {}
        }
        return new Step(id,kind,0,0,config);
    }
    static void contract(Kind kind) throws Exception {
        if(kind==Kind.INPUT)return;
        var adapter=WorkflowRun.adapter(kind);
        var configure=adapter.getMethod("configure",QuPathGUI.class,Window.class,ImageData.class,JsonObject.class);
        require(Modifier.isStatic(configure.getModifiers()) && configure.getReturnType()==JsonObject.class, kind+" settings");
        var executor=switch(kind) {
            case SAVE_RESULTS, OMERO_RESULTS -> adapter.getMethod(kind==Kind.SAVE_RESULTS?"save":"publish",
                    Map.class,JsonObject.class,Path.class,String.class,BooleanSupplier.class,BiConsumer.class);
            default -> adapter.getMethod("run",QuPathGUI.class,Project.class,List.class,JsonObject.class,Path.class,
                    BooleanSupplier.class,BiConsumer.class);
        };
        require(Modifier.isStatic(executor.getModifiers()),kind+" run");
        if(kind==Kind.ANALYSIS || kind==Kind.TRACK_ANALYSIS || kind==Kind.PLATE_ANALYSIS)adapter.getMethod("runWithResults",QuPathGUI.class,Project.class,List.class,Map.class,
                JsonObject.class,Path.class,BooleanSupplier.class,BiConsumer.class);
        if(kind==Kind.HCS_PLATE)adapter.getMethod("runSource",QuPathGUI.class,Project.class,JsonObject.class,Path.class,
                String.class,BooleanSupplier.class,BiConsumer.class);
    }
    static Set<Port> declared(JsonObject json,String key) {
        var result=EnumSet.noneOf(Port.class);
        for(var item:json.getAsJsonArray(key))result.add(Port.valueOf(item.getAsString()));
        return result;
    }
    static void retentionDefaults() {
        require(!Workflow.example().step("denoise").keepOutputInProject(), "starter output retained");
        for (var kind : Kind.values()) {
            var step = Step.create("fresh", kind, 0, 0);
            require(step.settings().has(KEEP_OUTPUT) == kind.offersRetention(), "retention key for " + kind);
            if (!kind.offersRetention()) continue;
            require(!step.keepOutputInProject() && step.adapterSettings().isEmpty(), "new " + kind);
            var src = sample(Kind.INPUT,"images");
            var legacyStep = sample(kind,"saved");
            var legacy = new Workflow(1, kind.isSource() ? List.of(legacyStep) : List.of(src,legacyStep), List.of());
            require(legacyStep.keepOutputInProject(), "implicit legacy choice");
            var fresh = legacy.withRetentionDefaults(null);
            require(!fresh.step("saved").keepOutputInProject(),"new MCP " + kind);
            require(legacy.withRetentionDefaults(legacy).step("saved").keepOutputInProject(),"preserve legacy " + kind);
            require(!legacy.withRetentionDefaults(fresh).step("saved").keepOutputInProject(),"preserve off " + kind);
            var optedIn = legacy.withRetentionDefaults(legacy);
            require(optedIn.withRetentionDefaults(fresh).step("saved").keepOutputInProject(),"explicit on " + kind);
            require(!fresh.withRetentionDefaults(optedIn).step("saved").keepOutputInProject(),"explicit off " + kind);
            if (kind == Kind.HCS_PLATE) {
                var blank = new Workflow(1, List.of(step), List.of());
                require(blank.separateFields() && step.needsSettings(),"blank plate");
                require(blank.issues().get("fresh").stream().anyMatch(i -> i.message().contains("Choose a plate")), "missing plate");
            }
        }
        System.out.println("RETENTION_DEFAULTS_OK");
    }

    public static void main(String[] args)throws Exception {
        retentionDefaults();
        var specs=new EnumMap<Kind,JsonObject>(Kind.class);
        for(var e:JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonArray()){
            var spec=e.getAsJsonObject();
            specs.put(Kind.valueOf(spec.get("kind").getAsString()),spec);
        }
        var rows=new ArrayList<String>();rows.add("From,To,Port,Disposition");
        int accepted=0,converted=0,blocked=0;
        var src=sample(Kind.INPUT,"images");
        for (var k:Kind.values()) {
            require(declared(specs.get(k),"inputs").equals(new HashSet<>(k.inputs())),k+" inputs");
            require(declared(specs.get(k),"outputs").equals(new HashSet<>(k.outputs())),k+" outputs");
            contract(k);
            System.out.println("ADAPTER "+k.name()+" "+k.category());
        }
        for(var from:Kind.values())for(var to:Kind.values())for(var port:Port.values()){
            boolean valid=declared(specs.get(from),"outputs").contains(port)
                    && declared(specs.get(to),"inputs").contains(port)
                    && (to!=Kind.OMERO_RESULTS||from==Kind.ANALYSIS)
                    && (to!=Kind.COMPARE_SEGMENTATIONS||Set.of(Kind.SEGMENTATION,Kind.PIXELS,Kind.WATERSHED).contains(from))
                    && (to!=Kind.TRACK_ANALYSIS||port==Port.MEASUREMENTS||Set.of(Kind.TRACKASTRA,Kind.CONFLUENCE).contains(from));
            boolean legacy=from==Kind.SEGMENTATION && to==Kind.ANALYSIS && port==Port.IMAGES;
            boolean found=false;
            if(!to.isSource()){
                var list=new ArrayList<Step>();
                var links=new ArrayList<Link>();
                var start=sample(from,"s");
                if(!from.isSource()) {
                    list.add(src);
                    if (from==Kind.TRACKASTRA) {
                        list.add(sample(Kind.WATERSHED,"cells"));
                        links.add(new Link("images","cells"));
                        links.add(new Link("cells","s",Port.OBJECTS));
                    } else links.add(new Link("images","s"));
                }
                list.add(start);
                var inputId=from.isSource()?"s":"images";
                if(to==Kind.COMPARE_SEGMENTATIONS){
                    list.add(sample(Kind.WATERSHED,"second"));
                    links.add(new Link(inputId,"second"));
                    links.add(new Link("second","t",Port.OBJECTS));
                }
                if(to==Kind.TRACK_ANALYSIS && (from!=Kind.TRACKASTRA||port!=Port.RESULTS)){
                    list.add(sample(Kind.WATERSHED,"second"));
                    list.add(sample(Kind.TRACKASTRA,"tracks"));
                    links.add(new Link(inputId,"second"));
                    links.add(new Link("second","tracks",Port.OBJECTS));
                    links.add(new Link("tracks","t",Port.RESULTS));
                }
                list.add(sample(to,"t"));
                links.add(new Link("s","t",port));
                var graph=new Workflow(1,list,links);
                found=graph.issues().get("t").stream().noneMatch(i->i.level().equals("error"));
                require(!found||graph.links().stream().anyMatch(l->l.target().equals("t")),"Missing target link");
            } else {
                // Source steps are forbidden targets, even when a second project source is requested.
                var test=List.of(sample(from,"s"),sample(to,"t"));
                try {new Workflow(1,test,List.of(new Link("s","t",port))).order();found=true;}
                catch(IllegalArgumentException expected){}
            }
            require(found==(valid||legacy),from+" -> "+to+" via "+port+" expected "+valid+", got "+found);
            if(legacy)converted++;else if(found)accepted++;else blocked++;
            rows.add(from.name()+","+to.name()+","+port+","+(legacy?"Legacy":found?"Compatible":"Blocked"));
        }
        Files.write(Path.of(args[1]),rows);
        var measurement=new Link("s","a",Port.MEASUREMENTS);
        for(var kind:List.of(Kind.SEGMENTATION,Kind.PIXELS,Kind.WATERSHED)){
            var off=new JsonObject();off.addProperty(kind==Kind.WATERSHED?"makeMeasurements":"measurements",false);
            var mid=new Step("s",kind,0,0,off);
            expectInvalid(()->new Workflow(1,List.of(src,mid,sample(Kind.ANALYSIS,"a")),
                    List.of(new Link("images","s"),measurement)).order());
        }
        var links=List.of(new Link("images","s"),new Link("s","a"));
        var graph=new Workflow(1,List.of(src,sample(Kind.DENOISE,"s"),sample(Kind.IMAGE_CHECK,"a")),links);
        expectInvalid(()->new Workflow(1,graph.steps(),List.of(links.getFirst(),links.getFirst())));
        expectInvalid(()->new Workflow(1,graph.steps(),List.of(links.getLast(),new Link("a","s"))));
        require(graph.issues(k->k!=Kind.DENOISE).get("s").stream().anyMatch(i->i.level().equals("error")),"missing adapter");
        var bypass=new Step("s",Kind.DENOISE,0,0,null,true);
        require(new Workflow(1,List.of(src,bypass,sample(Kind.IMAGE_CHECK,"a")),links).order().size()==3,"image bypass");
        var both=List.of(new Link("images","a"),new Link("images","b"),new Link("a","c",Port.MEASUREMENTS),
                new Link("b","c",Port.MEASUREMENTS));
        var fan=new Workflow(1,List.of(src,sample(Kind.WATERSHED,"a"),sample(Kind.SEGMENTATION,"b"),sample(Kind.ANALYSIS,"c")),both);
        require(fan.through("c").order().size()==4 && fan.through("a").order().size()==2,"fan-in or partial order");
        require(!fan.step("c").bypass() && fan.step("c").needsSettings(),"required setup");
        require(!sample(Kind.INTERACTIVE_ANALYSIS,"a").needsSettings(),"deferred setup");
        try(var ep=new GraphEndpoint(new byte[0],s->{});var client=HttpClient.newHttpClient()){
            String page=ep.page()+"state";ep.update("first");
            var first=client.send(HttpRequest.newBuilder(URI.create(page)).build(),HttpResponse.BodyHandlers.ofString());
            var rev=first.headers().firstValue("X-CI-Revision").orElseThrow();
            var poll=HttpRequest.newBuilder(URI.create(page+"?since="+rev)).build();
            ep.update("first");
            require(client.send(poll,HttpResponse.BodyHandlers.ofString()).statusCode()==204,"unchanged graph");
            ep.update("second");
            require(client.send(poll,HttpResponse.BodyHandlers.ofString()).body().equals("second"),"changed graph");
        }
        System.out.printf("MATRIX_OK %d kinds %d compatible %d legacy %d blocked%n",specs.size(),accepted,converted,blocked);
    }
}
