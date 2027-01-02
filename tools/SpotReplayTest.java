package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectIO;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;

public class SpotReplayTest {
    public static void main(String[] args) throws Exception {
        qupath.lib.images.servers.ImageServers.getServerBuilderFactory();
        qupath.lib.scripting.QP.getCoreClasses();
        var dir=Path.of(args[0]).toRealPath();
        var project=ProjectIO.loadProject(dir.resolve("project.qpproj").toFile(),BufferedImage.class);
        var wf="Moving spots.json";
        var run=new AnimationRun(project,wf,WorkflowRunDirectory.history(project.getPath(),wf).getFirst());
        var opt=new AnimationExport.Options("Moving spots","Synthetic test movie",720,60,true,true,Map.of(),false);
        var report=new AnimationExport(run,run.inputs.getFirst(),opt,()->false,System.out::println).write(dir.resolve("Spots.html"));
        if(!report.warnings().isEmpty())throw new AssertionError(report);
        var html=Files.readString(dir.resolve("Spots.html"));
        if(!html.contains("\"paths\":16")||!html.contains("\"count\":960"))throw new AssertionError("Missing movie overlays");
        System.out.println("SPOT_REPLAY_OK");
        System.exit(0);
    }
}
