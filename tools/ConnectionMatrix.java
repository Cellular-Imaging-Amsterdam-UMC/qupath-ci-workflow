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
            case CHANNEL_THRESHOLD -> config.addProperty("channel","DAPI");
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

    static void dataConnections() {
        var source=sample(Kind.INPUT,"source");
        var segment=sample(Kind.SEGMENTATION,"segment");
        var pixels=sample(Kind.PIXELS,"regions");
        var filter=sample(Kind.FILTER_OBJECTS,"filter");
        filter.settings().addProperty("valueSource","MEASUREMENT");
        filter.settings().addProperty("measurement","Blue: Max");
        var report=sample(Kind.ANALYSIS,"report");
        var inputs=List.of(new Link("source","segment"),new Link("source","regions"));
        var graph=new Workflow(1,List.of(source,segment,pixels,filter,report),inputs);
        graph=DataConnections.connect(graph,"segment","filter",null,null);
        graph=DataConnections.connect(graph,"regions","filter",null,null);
        graph=DataConnections.connect(graph,"filter","report",null,null);
        require(graph.links().stream().filter(l->l.target().equals("filter"))
                .allMatch(l->l.port()==Port.MEASUREMENTS),"filter needs a measurement");
        require(graph.order().size()==5,"the joined input is executable");
        var original=graph;
        expectInvalid(()->DataConnections.connect(original,"segment","filter",null,null));
        expectInvalid(()->DataConnections.connect(original,"segment","source",null,null));
        var routed=new Link("segment","filter",Port.OBJECTS);
        var links=new ArrayList<>(graph.links());
        links.add(routed);
        var bends=List.of(new CanvasLayout.Point(218.5,102));
        var both=new Workflow(1,graph.steps(),links,graph.editor().route(CanvasLayout.key(routed),bends));
        var copy=JSON.fromJson(JSON.toJson(both),Workflow.class);
        require(copy.equals(both),"round trip retains typed routes and settings");
        var moved=DataConnections.connect(copy,"segment","report","segment","filter");
        require(DataConnections.between(moved,"segment","report").size()==2,"rewire both channels");
        require(moved.editor().routes().get("segment/report/OBJECTS").equals(bends),"transfer routed geometry");
        var removed=DataConnections.disconnect(moved,"segment","report");
        require(DataConnections.between(removed,"segment","report").isEmpty() && removed.editor().routes().isEmpty(),"disconnect both channels");
        var plate=sample(Kind.HCS_PLATE,"plate");
        var quality=sample(Kind.HCS_PLATE_QUALITY,"quality");
        var paired=DataConnections.connect(new Workflow(1,List.of(plate,quality),List.of()),"plate","quality",null,null);
        require(paired.links().stream().map(Link::port).toList().equals(List.of(Port.IMAGES,Port.OBJECTS)),
                "plate quality retains all fields and label coverage");
        var measurementsOff=sample(Kind.SEGMENTATION,"segment");
        measurementsOff.settings().addProperty("measurements",false);
        var offGraph=new Workflow(1,List.of(source,measurementsOff,filter),List.of(inputs.getFirst()));
        var invalid=DataConnections.connect(offGraph,"segment","filter",null,null);
        require(invalid.issues().get("filter").stream().anyMatch(i->i.level().equals("error")),"inactive measurements must be reported");
        for (var from : Kind.values()) for(var to : Kind.values()){
            var a=sample(from,"a");
            var b=sample(to,"b");
            var active=EnumSet.noneOf(Port.class);
            active.addAll(a.outputs());
            var common=active.clone();
            common.retainAll(b.kind().inputs());
            common.remove(Port.RESULTS);
            if(common.isEmpty())expectInvalid(()->DataConnections.choose(a,b,active));
            else require(common.contains(DataConnections.choose(a,b,active)),from+" → "+to+" incorrect Data mapping");
        }
        System.out.println("DATA_CONNECTIONS_OK");
    }

    static void copySteps() {
        var src=sample(Kind.INPUT,"source");
        var a=sample(Kind.SEGMENTATION,"nuclei");
        var b=sample(Kind.SEGMENTATION,"spots");
        var cfg=JsonParser.parseString("""
            {"assignment":{"enabled":true,"parentStep":"nuclei","childStep":"spots","prefix":"Keep"}}
            """).getAsJsonObject();
        var c=new Step("features",Kind.EXTRA_MEASUREMENTS,272,17,cfg);
        var wire=new Link("nuclei","features",Port.OBJECTS);
        var points=List.of(new CanvasLayout.Point(237,35));
        var layout=new CanvasLayout(Map.of("features",new CanvasLayout.Box(true,321,42)),
                Map.of(CanvasLayout.key(wire),points),
                List.of(new CanvasLayout.Group("Pair",List.of("nuclei","spots"),true)));
        var graph=new Workflow(1,List.of(src,a,b,c),List.of(new Link("source","nuclei"),
            new Link("source","spots"),wire,new Link("nuclei","features",Port.MEASUREMENTS),
            new Link("spots","features",Port.OBJECTS)),layout);
        var clip=StepSelection.copy(graph,Set.of("nuclei","spots","features"));
        var result=clip.paste(graph,340,380,true);
        var ids=result.ids();
        var pasted=result.graph();
        require(ids.size()==3 && pasted.steps().size()==7 && pasted.links().size()==8,"only internal links");
        var mapped=pasted.step(ids.get(2)).settings().getAsJsonObject("assignment");
        require(mapped.get("parentStep").getAsString().equals(ids.get(0)) &&
                mapped.get("childStep").getAsString().equals(ids.get(1)),"assignment references");
        require(pasted.editor().groups().getLast().members().equals(ids.subList(0,2)),"copied group");
        require(pasted.editor().boxes().get(ids.get(2)).equals(layout.boxes().get("features")),"preview");
        require(pasted.editor().routes().get(ids.getFirst()+"/"+ids.get(2)+"/OBJECTS").getFirst()
                .equals(new CanvasLayout.Point(580,420)),"translated bend");
        require(StepSelection.remove(pasted,Set.copyOf(ids)).equals(graph),"remove only copied steps and links");
        require(JSON.fromJson(JSON.toJson(pasted),Workflow.class).equals(pasted),"copies survive round trip");
        require(!clip.paste(pasted,900,20,false).ids().equals(ids),"paste fresh IDs");
        require(StepSelection.copy(graph,Set.of("source","nuclei")).paste(graph,640,40,true).ids().size()==1,"reuse input");
        expectInvalid(()->StepSelection.remove(graph,Set.of("source","features")));
        expectInvalid(()->StepSelection.copy(graph,Set.of("source")).paste(graph,30,30,false));
        System.out.println("SELECTION_COPY_DELETE_OK");
    }

    public static void main(String[] args)throws Exception {
        retentionDefaults();
        dataConnections();
        copySteps();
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
                    && (to!=Kind.COMPARE_SEGMENTATIONS||Set.of(Kind.SEGMENTATION,Kind.PIXELS,Kind.CHANNEL_THRESHOLD,Kind.WATERSHED).contains(from))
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
