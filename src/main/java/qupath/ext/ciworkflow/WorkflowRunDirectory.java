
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
