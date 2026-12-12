package qupath.ext.ciworkflow;

import qupath.lib.gui.QuPathGUI;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

final class ImageGroups {
    static final String KEY = "Image group";

    static String name(ProjectImageEntry<?> entry) {
        return entry.getMetadata().getOrDefault(KEY, "");
    }

    static void save(Project<BufferedImage> project, CiUi.ImageChoice choice) {
        var previous = new LinkedHashMap<ProjectImageEntry<BufferedImage>, String>();
        for (var entry : choice.images()) {
            var next = choice.groups().getOrDefault(entry, "");
            if (next.equals(name(entry))) continue;
            // Keep an explicit clear until the next run removes the old column from existing objects.
            previous.put(entry, entry.getMetadata().put(KEY, next));
        }
        if (previous.isEmpty()) return;
        try {
            project.syncChanges();
        } catch (IOException error) {
            previous.forEach((entry, old) -> {
                if (old == null) entry.getMetadata().remove(KEY);
                else entry.getMetadata().put(KEY, old);
            });
            throw new UncheckedIOException("Could not save image groups to the project.", error);
        }
    }

    static void updateObjects(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, BooleanSupplier cancelled) throws Exception {
        for (var entry : entries) {
            if (!entry.getMetadata().containsKey(KEY) || !entry.hasImageData()) continue;
            WorkflowImageSettings.check(cancelled);
            var data = entry.readImageData();
            try (var server = data.getServer()) {
                var group = name(entry);
                boolean changed = false;
                for (var object : WorkflowObjectSettings.measurementObjects(data.getHierarchy())) {
                    var existing = object.getMetadata().get(KEY);
                    if (Objects.equals(existing, group.isEmpty() ? null : group)) continue;
                    if (group.isEmpty()) object.getMetadata().remove(KEY);
                    else object.getMetadata().put(KEY, group);
                    changed = true;
                }
                if (changed) WorkflowImageObjects.saveObjects(gui, project, entry, data, "updating image groups", cancelled);
            }
        }
    }

    private ImageGroups() {}
}
