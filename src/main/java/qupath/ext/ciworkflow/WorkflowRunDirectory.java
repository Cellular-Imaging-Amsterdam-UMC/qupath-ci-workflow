
package qupath.ext.ciworkflow;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Locale;

final class WorkflowRunDirectory {
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss-SSS", Locale.ROOT);

    static String name(String requested) {
        var name = requested == null ? "" : requested.strip().replaceFirst("(?i)\\.json$", "");
        name = name.replaceAll("[^\\p{L}\\p{M}\\p{N} _.-]", "_").replaceAll("^[ .]+|[ .]+$", "");
        if (name.isEmpty()) return "Workflow";
        if (name.codePointCount(0, name.length()) > 70)
            name = name.substring(0, name.offsetByCodePoints(0, 70)).replaceFirst("[ .]+$", "");
        if (name.matches("(?i)(CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³])(?:\\..*)?")) name = "_" + name;
        return name;
    }

    static Path create(Path project, String name, Instant started) throws IOException {
        var root = Workflow.projectDirectory(project);
        var workflow = directory(directory(root, name), "runs");
        var stamp = TIMESTAMP.format(started.atZone(ZoneId.systemDefault()));
        for (int attempt = 1; ; attempt++) {
            var candidate = workflow.resolve(attempt == 1 ? stamp : stamp + "-" + attempt);
            try { return Files.createDirectory(candidate); }
            catch (FileAlreadyExistsException ignored) {}
        }
    }

    static java.util.List<Path> history(Path project,String filename) throws IOException {
        var root=Workflow.projectDirectory(project);
        var flow=root.resolve(name(filename));
        var runs=flow.resolve("runs");
        if(!regularFolder(flow)||!regularFolder(runs))return java.util.List.of();
        try(var stream=Files.list(runs)){
            return stream.filter(WorkflowRunDirectory::isRun)
                    .sorted(Comparator.reverseOrder()).toList();
        }
    }

    private static boolean isRun(Path p){
        return p.getFileName().toString().matches("\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d-\\d{3}(-\\d+)?") && regularFolder(p)
                && Files.isRegularFile(p.resolve("workflow.json"),LinkOption.NOFOLLOW_LINKS);
    }

    /** A run folder can be shared by two filenames after normalisation or truncation.
     * Refuse ambiguous ownership, linked paths and incomplete histories before deleting anything. */
    static void checkRemoval(Path project,String filename,Workflow expected,java.util.List<Path> selection) throws IOException {
        var file=Workflow.file(project,filename);
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file)
                || !Workflow.read(file).equals(expected))
            throw new IOException("The saved workflow changed. Reopen it before deleting.");
        var root=file.getParent();
        var flow=root.resolve(name(filename));
        if(!Files.notExists(flow,LinkOption.NOFOLLOW_LINKS)){
            if(!regularFolder(flow))throw new IOException("The workflow output folder is not a regular directory.");
            try(var paths=Files.list(root)){
                if(paths.anyMatch(p->!p.equals(file) && p.getFileName().toString().endsWith(".json")
                        && name(p.getFileName().toString()).equalsIgnoreCase(name(filename))))
                    throw new IOException("Two workflow names share this run folder. Rename one before deleting.");
            }
            var runs=flow.resolve("runs");
            if(!Files.notExists(runs,LinkOption.NOFOLLOW_LINKS)){
                if(!regularFolder(runs))throw new IOException("The runs folder is not a regular directory.");
                try(var paths=Files.list(runs)){
                    if(paths.anyMatch(p->!isRun(p)))
                        throw new IOException("Unexpected or incomplete entries in the runs folder. Review them before deleting.");
                }
            }
        }
        if(!history(project,filename).equals(selection))
            throw new IOException("The run list changed. Check Runs again.");
    }

    static void deleteDefinition(Path project,String filename,Workflow expected) throws IOException {
        checkRemoval(project,filename,expected,java.util.List.of());
        var file=Workflow.file(project,filename);
        var flow=file.getParent().resolve(name(filename));
        // Never recursively delete the project, a field project or unrelated files beside runs.
        if(regularFolder(flow)){
            Files.deleteIfExists(flow.resolve("runs"));
            try { Files.delete(flow); } catch(DirectoryNotEmptyException ignored) { /* Keep independent files. */ }
        }
        Files.delete(file);
    }

    static void requireRun(Path project,String filename,Path run)throws IOException{
        var flow=Workflow.projectDirectory(project).resolve(name(filename));
        var runs=flow.resolve("runs");
        if(!runs.equals(run.getParent()) || !regularFolder(flow) || !regularFolder(runs) || !isRun(run))
            throw new IOException("This run is no longer available.");
    }

    private static boolean regularFolder(Path p) {
        try {
            return Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS) && p.toRealPath().equals(p);
        } catch(IOException ex){return false;}
    }

    static Path archive(Path folder,String step) {
        var sub=folder.resolve(step);
        var zip=sub.resolve("analysis.zip");
        return folder.equals(sub.getParent()) && regularFolder(sub)
                && Files.isRegularFile(zip,LinkOption.NOFOLLOW_LINKS) ? zip : null;
    }

    /** Count logical file bytes recursively, without following symbolic links or directory junctions. */
    static long size(Path run) throws IOException {
        var visitor=new SimpleFileVisitor<Path>(){
            long bytes;
            private void check() throws IOException {
                if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException();
            }
            @Override public FileVisitResult preVisitDirectory(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                check();
                if(a.isOther() || !regularFolder(p))throw new IOException("Unexpected linked directory in run.");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                check();
                if(a.isRegularFile())bytes+=a.size();
                return FileVisitResult.CONTINUE;
            }
        };
        Files.walkFileTree(run,visitor);
        return visitor.bytes;
    }

    static Path referencedRun(java.util.Set<Path> runs,java.net.URI uri) throws IOException {
        if(!"file".equalsIgnoreCase(uri.getScheme()))return null;
        var file=Path.of(uri).toAbsolutePath().normalize();
        for(Path p=file;p!=null;p=p.getParent())if(runs.contains(p))return p;
        if(Files.exists(file))
            for(Path p=file.toRealPath();p!=null;p=p.getParent())if(runs.contains(p))return p;
        return null;
    }

    static void delete(Path project,String filename,Path run) throws IOException {
        requireRun(project,filename,run);
        var snapshot=run.resolve("workflow.json");
        // Never follow a link or junction, even if the directory came from another machine.
        Files.walkFileTree(run,new SimpleFileVisitor<>(){
            @Override public FileVisitResult preVisitDirectory(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                if(!regularFolder(p))throw new IOException("Unexpected linked directory in run.");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,java.nio.file.attribute.BasicFileAttributes a)throws IOException{
                if(!p.equals(snapshot))Files.delete(p);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path p,IOException error)throws IOException{
                if(error!=null)throw error;
                if(p.equals(run))Files.delete(snapshot);
                if(!p.equals(snapshot))Files.delete(p);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static qupath.lib.projects.Project<java.awt.image.BufferedImage> fieldProject(Path project,String filename,boolean create)throws IOException{
        var root=Workflow.projectDirectory(project);
        var flow=root.resolve(name(filename));
        var fields=flow.resolve("fields");
        if(create)fields=directory(directory(root,name(filename)),"fields");
        if(!regularFolder(flow)||!regularFolder(fields))return null;
        var path=fields.resolve("project.qpproj");
        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            return qupath.lib.projects.ProjectIO.loadProject(path.toFile(),java.awt.image.BufferedImage.class);
        if(!create)return null;
        try(var contents=Files.list(fields)){
            if(contents.findAny().isPresent())throw new IOException("Unexpected contents in the field project directory.");
        }
        var result=qupath.lib.projects.Projects.createProject(fields.toFile(),java.awt.image.BufferedImage.class);
        result.syncChanges();
        return result;
    }

    static Path quality(Path project,String filename,Path snapshot,String id,String file)throws IOException{
        if(snapshot==null)return latestFile(project,filename,id,file);
        var folder=snapshot.resolve(id);
        var report=folder.resolve(file);
        return regularFolder(folder) && Files.isRegularFile(report,LinkOption.NOFOLLOW_LINKS)?report:null;
    }

    /** A dated run must use its own export, never the latest result from another run. */
    static Path savedOutput(Path project, String filename, Path snapshot, Workflow.Step step) throws IOException {
        boolean results = step.kind() == Workflow.Kind.SAVE_RESULTS;
        for (var run : snapshot == null ? history(project, filename) : java.util.List.of(snapshot)) {
            var folder = run.resolve(step.id());
            if (!run.equals(folder.getParent()) || !regularFolder(folder)) continue;
            if (results) {
                folder = folder.resolve("results");
                if (!regularFolder(folder)) continue;
            }
            var manifest = folder.resolve(results ? "results.json" : "summary.json");
            if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) return manifest;
        }
        return null;
    }

    static Path latestAnalysisArchive(Path project, String workflowName, String stepId) throws IOException {
        return latestFile(project,workflowName,stepId,"analysis.zip");
    }

    static java.util.Map<String,ListRef[]> latestPreviews(Path project,String workflowName) throws IOException {
        var index=latestFile(project,workflowName,"","preview-entries.json");
        var result=new java.util.HashMap<String,ListRef[]>();
        if(index==null||Files.size(index)>8*1024*1024)return result;
        var json=Workflow.JSON.fromJson(Files.readString(index),com.google.gson.JsonObject.class);
        for(var item:json.entrySet()){
            var refs=new java.util.ArrayList<ListRef>();
            for(var ref:item.getValue().getAsJsonArray()){
                var pair=ref.getAsJsonArray();
                refs.add(new ListRef(pair.get(0).getAsString(),pair.get(1).getAsString()));
            }
            result.put(item.getKey(),refs.toArray(ListRef[]::new));
        }
        return result;
    }
    // Headless runs record their routed entries in the animation index only.
    static void restoreSpotEntries(Path project,String filename,Workflow graph,
                                   java.util.Map<String,ListRef[]> refs)throws IOException{
        if(graph.steps().stream().noneMatch(SpotFrames::supports))return;
        var archive=latestFile(project,filename,"",AnimationRecord.FILE);
        if(archive==null || !AnimationRun.regular(archive))return;
        var recorded=Workflow.read(archive.resolveSibling("workflow.json"));
        try(var zip=new java.util.zip.ZipFile(archive.toFile())){
            var index=AnimationRecord.GSON.fromJson(AnimationRun.text(zip,"index.json",32_000_000),AnimationRecord.Index.class);
            if(index==null||index.steps()==null)return;
            for(var step:graph.steps()){
                if(!SpotFrames.supports(step)||refs.containsKey(step.id()))continue;
                boolean match=recorded.steps().stream().anyMatch(s->s.id().equals(step.id())&&s.kind()==step.kind()
                        && !s.bypass() && s.settings().equals(step.settings()));
                if(match && index.steps().containsKey(step.id()))
                    refs.put(step.id(),index.steps().get(step.id()).stream()
                            .map(r->new ListRef(r.id(),r.name())).toArray(ListRef[]::new));
            }
        }
    }

    record ListRef(String id,String name){}

    private static Path latestFile(Path project,String workflowName,String stepId,String file) throws IOException {
        var workflow = Workflow.projectDirectory(project).resolve(name(workflowName));
        var runs = workflow.resolve("runs");
        if (!Files.isDirectory(workflow, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(runs, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var directories = Files.list(runs)) {
            return directories.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.reverseOrder())
                    .map(path -> path.resolve(stepId))
                    .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .map(path -> path.resolve(file))
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .findFirst().orElse(null);
        }
    }

    private static Path directory(Path parent, String name) throws IOException {
        var path = parent.resolve(name);
        try { Files.createDirectory(path); }
        catch (FileAlreadyExistsException ignored) {}
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().getParent().equals(parent))
            throw new IOException("The workflow run directory must be a regular folder in the project: " + path);
        return path;
    }

    private WorkflowRunDirectory() {}
}
