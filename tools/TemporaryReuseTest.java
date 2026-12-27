package qupath.ext.ciworkflow;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import qupath.lib.projects.*;
import qupath.lib.images.*;
import qupath.lib.images.servers.*;
import com.google.gson.*;
import static qupath.ext.ciworkflow.Workflow.*;
/** Run with -ea and prep-source.ome.tif from fixture.py in the current directory. */
public class TemporaryReuseTest {
 public static void main(String[] args)throws Exception{
    var folder=Files.createTempDirectory("ci-reuse-test-").toAbsolutePath();
    for(var mode:List.of("fresh","reuse","changed","deleted"))check(folder,mode);
    System.out.println("TEMPORARY_REUSE_OK");
 }
 static void check(Path folder,String mode)throws Exception{
    ImageServers.getServerBuilderFactory();qupath.lib.scripting.QP.getCoreClasses();

    if(mode.equals("fresh")){
       var project=Projects.createProject(folder.toFile(),BufferedImage.class);
       try(var server=ImageServers.buildServer(Path.of("prep-source.ome.tif").toAbsolutePath().toUri())){
          var entry=project.addImage(server.getBuilder());entry.setImageName("Test");
          entry.saveImageData(new ImageData<>(server,ImageData.ImageType.FLUORESCENCE));project.syncChanges();
       }
    }
    var proj=ProjectIO.loadProject(folder.resolve("project.qpproj").toFile(),BufferedImage.class);
    String band=mode.equals("changed")||mode.equals("deleted")?"Signal":"Nuclei";
    var cfg=JsonParser.parseString("{\"channels\":[\""+band+"\"],\"projection\":\"MAX\",\"crop\":\"NONE\",\"keepOutputInProject\":false}").getAsJsonObject();
    var src=Step.create("src",Kind.INPUT,0,0);
    var prep=new Step("prep",Kind.IMAGE_PREPARATION,0,0,cfg);
    var cfg2=cfg.deepCopy();cfg2.addProperty("projection","NONE");
    var second=new Step("prep2",Kind.IMAGE_PREPARATION,0,0,cfg2);
    var graph=new Workflow(1,List.of(src,prep,second),List.of(new Link("src","prep"),new Link("prep","prep2")));
    if(mode.equals("deleted")){
       var f=WorkflowRunDirectory.history(proj.getPath(),"Cache").getFirst().resolve("prep/0001-0001-prepared.ome.zarr");
       Files.move(f,f.resolveSibling("renamed.ome.zarr"));
    }
    var run=new WorkflowRun(null,proj,graph,"Cache",List.of(proj.getImageList().getFirst()),()->{});
    run.enableEditor(new RunMemory(),true,graph);
    var result=run.executeHeadless();run.series.close();
    System.out.println("CACHE "+mode+" "+result);
    assert result.get("state").getAsString().equals("Finished");
    assert proj.getImageList().size()==1;
    var paths=WorkflowRunDirectory.history(proj.getPath(),"Cache");
    if(mode.equals("reuse"))Files.move(paths.getLast(),folder.resolve("old-run"));
    for(String id:List.of("prep","prep2")){
       assert result.getAsJsonObject("steps").getAsJsonObject(id).get("state").getAsString().equals(mode.equals("reuse")?"Cached":"Done"):id;
       try(var server=ImageServers.buildServer(paths.getFirst().resolve(id+"/0001-0001-prepared.ome.zarr").toUri())){
         assert server.nTimepoints()==2 && server.nChannels()==1 && server.nZSlices()==1;
         assert server.getChannel(0).getName().equals(band);
       }
    }
    System.out.println("CACHE_OK "+mode);
 }
}
