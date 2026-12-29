package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Preserve input identity for the launcher even after temporary project entries are dropped. */
final class BilayersProvenance {
    private record Row(String id, String name, String well, String field, String sourceId) {}
    private final Map<String,Row> sources = new LinkedHashMap<>();
    private final Map<String,Row> origin = new HashMap<>();
    private final Map<String,List<Row>> exports = new LinkedHashMap<>();

    void input(List<ProjectImageEntry<BufferedImage>> entries) {
        for (var entry : entries) {
            var meta = entry.getMetadata();
            var row = new Row(entry.getID(), entry.getImageName(), meta.getOrDefault("HCS well",""),
                    meta.getOrDefault("HCS field",""),entry.getID());
            sources.put(entry.getID(), row);
            origin.put(entry.getID(), row);
        }
    }

    void route(Workflow.Step step, List<ProjectImageEntry<BufferedImage>> inputs,
               List<ProjectImageEntry<BufferedImage>> outputs) throws IOException {
        if (step.kind().producesProjectImages()) {
            for (int i = 0; i < outputs.size(); i++) {
                var image = outputs.get(i);
                String file = "";
                if (step.kind() == Workflow.Kind.IMAGE_PREPARATION && image.getURIs().size() == 1)
                    file = Path.of(image.getURIs().iterator().next()).getFileName().toString();
                int index = AnimationRecord.parentIndex(step, file, i, inputs.size(), outputs.size());
                if (index >= 0 && index < inputs.size()) origin.put(image.getID(),origin.get(inputs.get(index).getID()));
            }
        }
        if (step.kind() == Workflow.Kind.EXPORT) {
            var rows = new ArrayList<Row>();
            for (var entry : inputs) {
                var source = origin.get(entry.getID());
                if (source == null) throw new IOException("Unable to identify source for " + entry.getImageName());
                rows.add(new Row(entry.getID(),entry.getImageName(),source.well(),source.field(),source.id()));
            }
            exports.put(step.id(),rows);
        }
    }

    void append(JsonObject status) {
        status.add("sources",Workflow.JSON.toJsonTree(sources.values()));
        status.add("exports",Workflow.JSON.toJsonTree(exports));
    }
}
