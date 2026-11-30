
package qupath.ext.ciworkflow;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
        var root = (Files.isDirectory(project) ? project : project.getParent()).toRealPath();
        var workflow = directory(directory(root, "workflow runs"), name);
        var stamp = TIMESTAMP.format(started.atZone(ZoneId.systemDefault()));
        for (int attempt = 1; ; attempt++) {
            var candidate = workflow.resolve(attempt == 1 ? stamp : stamp + "-" + attempt);
            try { return Files.createDirectory(candidate); }
            catch (FileAlreadyExistsException ignored) {}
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
