
package qupath.ext.ciworkflow;

import qupath.lib.gui.prefs.PathPrefs;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

final class WorkflowRecent {
    static List<String> read(Path project) {
        try {
            var stored = PathPrefs.getUserPreferences().get(key(project), "[]");
            return Arrays.asList(Workflow.JSON.fromJson(stored, String[].class));
        } catch (RuntimeException error) {
            return List.of();
        }
    }

    static void remember(Path project, String file) {
        var entries = new ArrayList<>(read(project));
        entries.remove(file);
        entries.addFirst(file);
        PathPrefs.getUserPreferences().put(key(project), Workflow.JSON.toJson(entries.stream().limit(8).toArray(String[]::new)));
    }

    static void forget(Path project, String file) {
        var kept=read(project).stream().filter(name -> !file.equals(name)).toArray(String[]::new);
        PathPrefs.getUserPreferences().put(key(project),Workflow.JSON.toJson(kept));
    }

    private static String key(Path project) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(project.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
            return "ciWorkflow.recent." + HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private WorkflowRecent() {}
}
