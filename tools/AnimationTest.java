package qupath.ext.ciworkflow;

import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.Projects;
import static qupath.ext.ciworkflow.Workflow.*;

/** Run with -ea and the installed QuPath libraries. Uses an isolated synthetic project. */
public class AnimationTest {
    private static int frameWidth(com.google.gson.JsonObject data)throws Exception{
        int index=data.getAsJsonArray("scenes").asList().stream().map(e->e.getAsJsonObject())
                .filter(s->s.has("series")).findFirst().orElseThrow().getAsJsonObject("series")
                .getAsJsonArray("frames").get(0).getAsInt();
        var uri=data.getAsJsonArray("media").get(index).getAsString();
        var bytes=Base64.getDecoder().decode(uri.substring(uri.indexOf(',')+1));
        return javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes)).getWidth();
    }

    public static void main(String[] args)throws Exception{
        ImageServers.getServerBuilderFactory();
        qupath.lib.scripting.QP.getCoreClasses();
        var dir=Files.createTempDirectory("ci-presentation-");
        var project=Projects.createProject(dir.toFile(),BufferedImage.class);
        var input=Step.create("source",Kind.INPUT,0,0);
        var settings=new JsonObject();
        settings.addProperty("script","throw new Error('PRIVATE_SCRIPT_CONTENT')");
        var script=new Step("operation",Kind.GROOVY,300,0,settings);
        var graph=new Workflow(1,List.of(input,script),List.of(new Link("source","operation")));
        String title="Study </script><script>window.injected=true</script>";
        var run=WorkflowRunDirectory.create(project.getPath(),"Example",java.time.Instant.now());
        Files.writeString(run.resolve("workflow.json"),JSON.toJson(graph));
        for(int i=0;i<2;i++){
            var image=new BufferedImage(600,300,BufferedImage.TYPE_INT_RGB);
            var brush=image.createGraphics();
            brush.setColor(i==0?java.awt.Color.RED:java.awt.Color.GREEN);
            brush.fillRect(0,0,600,300);brush.dispose();
            var file=dir.resolve(i+".png");
            javax.imageio.ImageIO.write(image,"png",file.toFile());
            try(var server=ImageServers.buildServer(file.toUri())){
                var entry=project.addImage(server.getBuilder());
                entry.setImageName("Field "+i);
                entry.saveImageData(new ImageData<>(server,ImageData.ImageType.OTHER));
            }
        }
        project.syncChanges();
        var entries=project.getImageList();
        var record=new AnimationRecord();
        record.start(run);
        entries.getFirst().getMetadata().put("Image group","Control");
        entries.getLast().getMetadata().put("Image group","Treatment");
        entries.getLast().getMetadata().put("Biological replicate","Batch B");
        record.capture(input,entries,entries);
        entries.getLast().getMetadata().put("Image group","Edited after the run");
        record.capture(script,entries,entries);
        record.finish(Map.of(),true);
        var source=new AnimationRun(project,"Example",run);
        assert source.inputs.size()==2;
        assert source.compact && source.overlaySummary().equals("2 / 2 recorded overlays.");
        for(var ref:source.refs.get("operation")) assert source.overlay(ref).marks().isEmpty();
        assert source.design(source.inputs.getLast()).condition().equals("Treatment");
        var grouped=new AnimationExport.Options("Cohort","Study",640,10,true,false,Map.of(),false,1,320,true);
        var both=dir.resolve("cohort.html");
        new AnimationExport(source,source.inputs.getLast(),grouped,()->false,s->{}).write(both);
        String multiHtml=Files.readString(both);
        assert multiHtml.contains("Batch B") && multiHtml.contains("Field 0") && multiHtml.contains("Field 1");
        assert !multiHtml.contains("Edited after the run") && !multiHtml.contains("PRIVATE_SCRIPT_CONTENT");
        var cfg=new AnimationExport.Options(title,"Study",640,10,true,false,Map.of("operation","Measure each object"));
        var result=dir.resolve("show.html");
        var exporter=new AnimationExport(source,source.inputs.get(1),cfg,()->false,s->{});
        var estimate=exporter.estimate();
        assert !estimate.overBudget() && estimate.sampledFields()==0;
        var report=exporter.write(result);
        assert estimate.htmlBytes()==Files.size(result);
        assert AnimationExport.fileSize(1_565_350L).equals("1.6 MB");
        assert report.steps()==2 && report.media()==1;
        String html=Files.readString(result);
        assert html.contains("Measure each object") && html.contains("Field 1");
        assert !html.contains("Batch B");
        assert !html.contains("Field 0") && !html.contains("PRIVATE_SCRIPT_CONTENT");
        assert !html.contains("</script><script>") && !html.contains("__PRESENTATION__");
        assert AnimationFrames.sample(0,700,24)==0 && AnimationFrames.sample(23,700,24)==699;
        try{
            new AnimationExport(source,source.inputs.getFirst(),cfg,()->true,s->{}).write(result);
            throw new AssertionError("Cancellation ignored");
        }catch(CancellationException expected){assert Files.readString(result).equals(html);}
        Files.writeString(run.resolve("preview-entries.json"),JSON.toJson(Map.of("source",List.of(List.of(entries.get(1).getID(),"Field 1")))));
        // Old JSON snapshots stay readable even after the project changes.
        var oldFile=run.resolve(AnimationRecord.FILE);
        var oldLayer=new AnimationRecord.Layer(1,List.of(new AnimationRecord.Mark(0,0,2.1,3.8,"M11 45L33 24Z","#00ff00")),
                Map.of("Cell",1),Map.of(),Map.of());
        var oldRef=new AnimationRecord.Ref("1","1","Field 0","","layers/1.json");
        var oldIndex=new AnimationRecord.Index(1,Map.of("source",source.refs.get("source"),
                "operation",List.of(oldRef)),Map.of(),null);
        try(var zip=new java.util.zip.ZipOutputStream(Files.newOutputStream(oldFile))){
            zip.putNextEntry(new java.util.zip.ZipEntry("index.json"));
            zip.write(AnimationRecord.GSON.toJson(oldIndex).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry(oldRef.overlay()));
            zip.write(AnimationRecord.GSON.toJson(oldLayer).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        var previous=new AnimationRun(project,"Example",run);
        assert !previous.compact && previous.overlay(oldRef).equals(oldLayer);
        Files.delete(oldFile);
        var legacy=new AnimationRun(project,"Example",run);
        assert legacy.legacy && legacy.inputs.size()==1 && legacy.inputs.getFirst().ref().name().equals("Field 1");
        // The chosen field changes the focus, never the plate-wide selection.
        var plateDir=WorkflowRunDirectory.create(project.getPath(),"Plate",java.time.Instant.now());
        var plateSettings=JsonParser.parseString("""
                {"keepOutputInProject":true,"wells":{"A01":{"selected":true,"content":"CTL"},
                "A02":{"selected":true,"content":"C1"},"A03":{"selected":false,"content":"E"}}}""").getAsJsonObject();
        var plateStep=new Step("plate",Kind.HCS_PLATE,0,0,plateSettings);
        var plateGraph=new Workflow(1,List.of(plateStep),List.of());
        Files.writeString(plateDir.resolve("workflow.json"),JSON.toJson(plateGraph));
        for(int i=0;i<2;i++){
            entries.get(i).getMetadata().put("HCS plate","Example");
            entries.get(i).getMetadata().put("HCS well","A0"+(i+1));
        }
        var plateRecord=new AnimationRecord();
        plateRecord.start(plateDir);
        plateRecord.capture(plateStep,entries,entries);
        plateRecord.finish(Map.of(),true);
        var plate=new AnimationRun(project,"Plate",plateDir);
        for(int i=0;i<2;i++){
            var chosen=plate.inputs.get(i);
            var view=AnimationPlate.build(plate,chosen,new AnimationFrames(plate,1440,24,()->{},ignored->{}));
            assert view.acquired()==2 && view.fields()==2 && view.wells().size()==3;
            assert view.focus().equals("A0"+(i+1));
            assert view.wells().stream().filter(w->w.media()>=0).count()==2;
            assert view.wells().stream().filter(AnimationPlate.Well::selected).count()==2;
            assert !view.wells().getLast().selected();
        }
        // Each well carries its own pixels, without exposing non-recorded A03.
        for(int i=0;i<2;i++){
            var chosen=plate.inputs.get(i);
            new AnimationExport(plate,chosen,cfg,()->false,x->{}).write(result);
            var contents=Files.readString(result);
            var deck=JsonParser.parseString(contents.split("const D=",2)[1].split(";\\Rconst ",2)[0]).getAsJsonObject();
            var replays=deck.getAsJsonObject("wellReplays");
            String other=i==0?"A02":"A01";
            assert replays.keySet().equals(Set.of(other));
            var encoded=Base64.getDecoder().decode(replays.get(other).getAsString());
            try(var in=new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(encoded))){
                var alt=JsonParser.parseString(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
                assert alt.get("input").getAsString().equals("Field "+(1-i));
                assert !alt.getAsJsonArray("media").get(0).equals(deck.getAsJsonArray("media").get(2));
            }
        }
        var single=new AnimationExport.Options("Test","",1440,10,true,false,Map.of(),false);
        new AnimationExport(plate,plate.inputs.getFirst(),single,()->false,x->{}).write(result);
        assert !Files.readString(result).contains("Field 1");
        // Same well with two non-consecutive field names. A limited export must
        // include the requested field even when it comes last in the saved order.
        entries.get(1).getMetadata().put("HCS well","A01");
        entries.getFirst().getMetadata().put("HCS field","A/1/0");
        entries.getLast().getMetadata().put("HCS field","A/1/7");
        var chosen=plate.inputs.getLast();
        var compact=AnimationPlate.build(plate,chosen,new AnimationFrames(plate,1440,24,()->{},ignored->{}));
        assert compact.wells().getFirst().choices().size()==1;
        assert compact.wells().getFirst().choices().getFirst().entryId().equals(chosen.ref().id());
        var multi=new AnimationExport.Options("Test","",1440,10,true,false,Map.of(),true,2);
        assert multi.extraSize()==0;
        var export=new AnimationExport(plate,chosen,multi,()->false,s->{});
        var forecast=export.estimate();
        assert forecast.sampledFields()==1;
        export.write(result);
        assert Math.abs(forecast.htmlBytes()-Files.size(result))<200;
        for(int edge:List.of(-1,1,255,2049)){
            try{
                new AnimationExport.Options("Test","",1440,10,true,false,Map.of(),true,2,edge);
                throw new AssertionError("Invalid extra size accepted");
            }catch(IllegalArgumentException expected){}
        }
        var deck=JsonParser.parseString(Files.readString(result).split("const D=",2)[1].split(";\\Rconst ",2)[0]).getAsJsonObject();
        var fields=deck.getAsJsonObject("plate").getAsJsonArray("wells").get(0).getAsJsonObject().getAsJsonArray("choices");
        assert fields.size()==2;
        assert fields.get(0).getAsJsonObject().get("label").getAsString().equals("Field 0");
        assert fields.get(1).getAsJsonObject().get("label").getAsString().equals("Field 7");
        assert fields.get(1).getAsJsonObject().get("key").getAsString().equals("A01");
        assert deck.getAsJsonObject("wellReplays").has("A01/0");
        var sized=new AnimationExport.Options("Test","",1440,10,true,false,Map.of(),true,2,320);
        var custom=new AnimationExport(plate,chosen,sized,()->false,s->{});
        assert custom.estimate().htmlBytes()<forecast.htmlBytes();
        custom.write(result);
        var customDeck=JsonParser.parseString(Files.readString(result).split("const D=",2)[1].split(";\\Rconst ",2)[0]).getAsJsonObject();
        assert frameWidth(customDeck)==600;
        var packed=Base64.getDecoder().decode(customDeck.getAsJsonObject("wellReplays").get("A01/0").getAsString());
        try(var in=new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(packed))){
            assert frameWidth(JsonParser.parseString(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject())==320;
        }
        try{
            new AnimationExport(plate,chosen,sized,()->true,s->{}).estimate();
            throw new AssertionError("Estimation ignored cancellation");
        }catch(CancellationException expected){}
        entries.getFirst().getMetadata().put("HCS replicate","Other");
        assert AnimationPlate.counts(plate,chosen).equals(List.of(1));
        System.out.println("ANIMATION_TEST_OK");
    }
}
