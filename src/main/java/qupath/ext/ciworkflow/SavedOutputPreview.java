package qupath.ext.ciworkflow;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Preview the files actually saved, never a plot excluded by the Save Results settings. */
final class SavedOutputPreview {
    private SavedOutputPreview() {}

    static List<StepPreview.Chart> read(Path manifest) throws IOException {
        if (!regular(manifest) || Files.size(manifest) > 8 * 1024 * 1024)
            return message("Output summary unavailable");
        try (var reader = Files.newBufferedReader(manifest)) {
            var json = JsonParser.parseReader(reader).getAsJsonObject();
            if (manifest.endsWith("summary.json")) {
                int n = json.getAsJsonArray("images").size();
                return message(n == 1 ? "Exported 1 image entry" : "Exported " + n + " image entries");
            }
            var charts = new ArrayList<StepPreview.Chart>();
            var sources = json.getAsJsonArray("analyses");
            int tables = 0, text = 0, other = 0;
            for (var source : sources) {
                var analysis = source.getAsJsonObject();
                String prefix = sources.size() > 1 ? analysis.get("step").getAsString() + " · " : "";
                if (analysis.has("text")) text++;
                for (var element : analysis.getAsJsonArray("items")) {
                    var item = element.getAsJsonObject();
                    if (item.has("error") || !item.has("path")) continue;
                    String kind = item.get("kind").getAsString();
                    String name = item.get("path").getAsString();
                    if (kind.equals("table")) tables++;
                    else if (Set.of("plot","image").contains(kind) && png(manifest, name) != null)
                        charts.add(new StepPreview.Chart(prefix + item.get("title").getAsString(), name));
                    else other++;
                }
            }
            if (!charts.isEmpty()) return List.copyOf(charts);
            var parts = new ArrayList<String>();
            if (tables > 0) parts.add(tables + (tables == 1 ? " table" : " tables"));
            if (text > 0) parts.add(text + (text == 1 ? " log" : " logs"));
            if (regular(manifest.resolveSibling("report.pdf"))) parts.add("PDF");
            if (other > 0) parts.add(other + (other == 1 ? " other item" : " other items"));
            return message(parts.isEmpty() ? "No files selected for preview" : "Saved " + String.join(" · ", parts));
        }
    }

    private static List<StepPreview.Chart> message(String text) {
        return List.of(new StepPreview.Chart(text, null));
    }

    // Manifests may come from reopened projects. Only allow local, regular PNGs under this results folder.
    static Path png(Path manifest, String relative) throws IOException {
        if (relative == null || !relative.toLowerCase(Locale.ROOT).endsWith(".png")) return null;
        var root = manifest.getParent();
        var name = Path.of(relative);
        if (name.getRoot() != null || !name.equals(name.normalize())) return null;
        var file = root.resolve(name).normalize();
        if (!file.startsWith(root) || !regular(file) || !file.toRealPath().startsWith(root.toRealPath())) return null;
        long bytes = Files.size(file);
        return bytes > 0 && bytes <= 16_000_000 ? file : null;
    }

    private static boolean regular(Path file) {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
    }
}
