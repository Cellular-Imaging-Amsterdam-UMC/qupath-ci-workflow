package qupath.ext.ciworkflow;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

/** Run with -ea and the QuPath app and workflow JARs. Pass a saved run to check it read-only. */
public class SavedOutputPreviewTest {
    public static void main(String[] args) throws Exception {
        var run = Path.of(args[0]).toRealPath();
        var graph = Workflow.read(run.resolve("workflow.json"));
        var flow = run.getParent().getParent();
        var project = flow.getParent().getParent();
        String name = flow.getFileName().toString();
        int tested = 0;
        for (var step : graph.steps()) {
            if (step.kind() != Workflow.Kind.SAVE_RESULTS && step.kind() != Workflow.Kind.EXPORT) continue;
            var manifest = WorkflowRunDirectory.savedOutput(project,name,run,step);
            assert manifest != null && manifest.startsWith(run) : step.id();
            var latest = WorkflowRunDirectory.savedOutput(project,name,null,step);
            assert latest != null : step.id();
            var items = SavedOutputPreview.read(manifest);
            assert !items.isEmpty();
            assert SavedOutputPreview.png(manifest,"../plot.png") == null;
            assert SavedOutputPreview.png(manifest,manifest.resolveSibling("plot.png").toString()) == null;
            for (var item : items) {
                if (item.path() == null) {
                    assert !item.title().isBlank();
                    System.out.println(step.id()+" "+item.title());
                    continue;
                }
                var bytes = StepPreview.render(null,manifest,step,false,item.path());
                assert bytes[0]==(byte)0x89 && bytes[1]=='P' : "Expected a PNG";
                var image = ImageIO.read(new ByteArrayInputStream(bytes));
                assert image != null && Math.max(image.getWidth(),image.getHeight()) <= 720;
                System.out.println(step.id()+" "+item.title()+" "+image.getWidth()+"x"+image.getHeight());
                var resized=StepPreview.render(null,manifest,step,false,item.path(),new StepPreview.PlotSize(1400,950));
                var fit=ImageIO.read(new ByteArrayInputStream(resized));
                assert fit.getWidth()<=1400 && fit.getHeight()<=950;
                assert fit.getWidth()>=image.getWidth() && fit.getHeight()>=image.getHeight();
            }
            tested++;
        }
        assert tested > 0;
    }
}
