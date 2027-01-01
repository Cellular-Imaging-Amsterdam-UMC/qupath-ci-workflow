package qupath.ext.ciworkflow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Run with -ea and the QuPath app and workflow JARs. All inputs are synthetic. */
public class WorkflowRemovalTest {
    interface Check { void run() throws IOException; }
    static void refuses(Check check) throws IOException {
        try { check.run(); } catch(IOException expected) { return; }
        throw new AssertionError("Unsafe workflow removal was allowed.");
    }

    public static void main(String[] args) throws Exception {
        Path project=Files.createTempDirectory("workflow-removal").toRealPath();
        var saved=Workflow.example();
        String prefix="A".repeat(70);
        String first=prefix+"1.json",second=prefix+"2.json";
        saved.save(project,first);
        var file=Workflow.file(project,first);
        var folder=WorkflowRunDirectory.create(project,WorkflowRunDirectory.name(first), Instant.now());
        Files.copy(file,folder.resolve("workflow.json"));
        var selection=List.of(folder);
        var external=Files.writeString(folder.getParent().getParent().resolve("notes.txt"),"keep");
        WorkflowRunDirectory.checkRemoval(project,first,saved,selection);
        refuses(()->WorkflowRunDirectory.deleteDefinition(project,first,saved));
        saved.save(project,second);
        refuses(()->WorkflowRunDirectory.checkRemoval(project,first,saved,selection));
        Files.delete(Workflow.file(project,second));
        var unknown=Files.createDirectory(folder.getParent().resolve("unrelated"));
        refuses(()->WorkflowRunDirectory.checkRemoval(project,first,saved,selection));
        Files.delete(unknown);
        var changed=new Workflow(1,List.of(saved.steps().getFirst()),List.of());
        changed.save(project,first);
        refuses(()->WorkflowRunDirectory.checkRemoval(project,first,saved,selection));
        saved.save(project,first);
        assert Files.exists(folder.resolve("workflow.json"));
        WorkflowRunDirectory.delete(project,first,folder);
        WorkflowRunDirectory.deleteDefinition(project,first,saved);
        assert Files.notExists(file) && Files.readString(external).equals("keep");
        Files.delete(external);
        Files.delete(external.getParent());
        Files.delete(file.getParent());
        Files.delete(project);
        System.out.println("WORKFLOW_REMOVAL_GUARDS_OK");
    }
}
