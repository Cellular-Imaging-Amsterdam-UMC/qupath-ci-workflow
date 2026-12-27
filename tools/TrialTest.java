package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServers;
import qupath.lib.projects.Projects;
import qupath.lib.projects.ProjectIO;
import qupath.lib.regions.ImagePlane;
import qupath.lib.objects.PathObjects;
import qupath.lib.roi.ROIs;
import static qupath.ext.ciworkflow.Workflow.*;

/** Run with assertions enabled and a two-channel OME-TIFF from tools/fixture.py. */
public class TrialTest {
    static Step node(String id,Kind kind,String settings) {
        return new Step(id,kind,0,0,JsonParser.parseString(settings).getAsJsonObject());
    }
    public static void main(String[] args)throws Exception {
        ImageServers.getServerBuilderFactory();
        qupath.lib.scripting.QP.getCoreClasses();
        var input=node("source",Kind.INPUT,"{\"deleteAnnotations\":true}");
        var check=node("check",Kind.IMAGE_CHECK,"""
                {"channels":[],"calibration":true,"maxPercent":1,"onFailure":"STOP"}""");
        var code=node("code",Kind.GROOVY,"{\"script\":\"throw new Error('must never run')\"}");
        var upload=node("publish",Kind.OMERO_RESULTS,"{}");
        var graph=new Workflow(1,List.of(input,check,code,upload),List.of(new Link("source","check"),new Link("check","code")));
        var dir=Files.createTempDirectory("ci-test-fixture-");
        var project=Projects.createProject(dir.toFile(),BufferedImage.class);
        try(var server=ImageServers.buildServer(Path.of(args[0]).toAbsolutePath().toUri())){
            var e=project.addImage(server.getBuilder());
            var data=e.readImageData();
            data.setImageType(ImageData.ImageType.FLUORESCENCE);
            data.getHierarchy().addObject(PathObjects.createAnnotationObject(ROIs.createRectangleROI(10,10,20,20,ImagePlane.getDefaultPlane())));
            e.saveImageData(data);
            data.getServer().close();
            project.syncChanges();
            var before=Files.readAllBytes(e.getEntryPath().resolve("data.qpdata"));
            var request=new WorkflowTrial.Request("source",e.getID(),"","",4,4,64,64,1,1,false);
            var test=new WorkflowTrial();
            test.execute(graph,project,List.of(e),request,()->{});
            var status=test.state();
            assert status.get("state").getAsString().equals("Finished"):status;
            assert status.getAsJsonArray("excluded").size()==2;
            assert Arrays.equals(before,Files.readAllBytes(e.getEntryPath().resolve("data.qpdata")));
            assert !Files.exists(dir.resolve("ci-workflows"));
            var copy=ProjectIO.loadProject(test.directory().resolve("project.qpproj").toFile(),BufferedImage.class);
            var entry=copy.getImageList().getFirst();
            assert entry.readHierarchy().getAnnotationObjects().isEmpty();
            try(var local=entry.getServerBuilder().build()){
                assert local.getWidth()==64 && local.getHeight()==64;
                assert local.getURIs().stream().allMatch(uri->Path.of(uri).startsWith(test.directory()));
            }
            var invalid=node("check",Kind.IMAGE_CHECK,"""
                {"channels":["Not in this file"],"calibration":true,"maxPercent":1,"onFailure":"STOP"}""");
            var issue=WorkflowAudit.inspect(new Workflow(1,List.of(input,invalid),List.of(new Link("source","check"))),
                    project,List.of(e),()->false,ignored->{});
            assert issue.toString().contains("Missing channel");
            var single=node("prep",Kind.IMAGE_PREPARATION,"{}");
            String channel=data.getServer().getChannel(0).getName();
            var cfg=single.settings();cfg.add("channels",Workflow.JSON.toJsonTree(List.of(channel)));
            cfg.addProperty("projection","NONE");cfg.addProperty("crop","NONE");cfg.addProperty("keepOutputInProject",false);
            var colocalize=node("extra",Kind.EXTRA_MEASUREMENTS,"{\"colocalization\":true}");
            var branch=new Workflow(1,List.of(input,single,invalid,colocalize),List.of(new Link("source","prep"),
                    new Link("prep","check"),new Link("prep","extra")));
            var audit=WorkflowAudit.inspect(branch,project,List.of(e),()->false,ignored->{});
            assert audit.toString().contains("Missing or ambiguous channel") && audit.toString().contains("at least two channels"):audit;
            var failure=new WorkflowRun(null,project,branch,"Cleanup",List.of(e),()->{}).executeHeadless();
            assert failure.get("state").getAsString().equals("Failed"):failure;
            assert project.getImageList().size()==1;
            assert failure.getAsJsonObject("outputCleanup").get("removed").getAsInt()==1;
            assert failure.getAsJsonObject("metrics").has("prep");
            assert !WorkflowInspection.describe(code).toString().contains("throw");
            var temp=test.directory();
            test.discard();
            for(int i=0;i<100 && Files.exists(temp);i++) Thread.sleep(50);
            assert !Files.exists(temp);
        }
        System.out.println("TRIAL_COPY_AND_PREFLIGHT_OK");
    }
}