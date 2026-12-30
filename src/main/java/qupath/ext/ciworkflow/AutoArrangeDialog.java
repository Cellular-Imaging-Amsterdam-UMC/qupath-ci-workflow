package qupath.ext.ciworkflow;

import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import java.util.*;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

/** Arrangement changes display settings only. Group creation always requires an explicit choice. */
final class AutoArrangeDialog {
    enum Layout {
        COLUMNS("Compact columns"), ROWS("Rows to fit the window");
        private final String label;
        Layout(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    enum Spacing { COMPACT, NORMAL, WIDE;
        @Override public String toString() { return label(this); }
    }

    record Options(Layout layout, int limit, Spacing spacing, boolean resize, boolean group, boolean routesOnly) {}

    static Optional<Options> show(Window owner) {
        var dialog = CiUi.<Options>dialog();
        dialog.initOwner(owner);
        dialog.setTitle("Auto Arrange");
        CiUi.stepHeader(dialog, "Auto Arrange");
        var layout = combo(Layout.values(), Layout.COLUMNS);
        layout.setId("arrange-layout");
        var limit = combo(new Integer[]{1,2,3,4,5,6}, 3);
        limit.setId("arrange-limit");
        var count = field("Maximum steps per column", limit);
        count.disableProperty().bind(layout.valueProperty().isEqualTo(Layout.ROWS));
        var spacing = combo(Spacing.values(), Spacing.NORMAL);
        spacing.setId("arrange-spacing");
        var resize = new CheckBox("Size cards by preview");
        resize.setId("arrange-resize");
        resize.setSelected(true);
        var group = new CheckBox("Group related steps");
        group.setId("arrange-groups");
        var form = new VBox(10, field("Layout", layout),
                note("Columns stack parallel branches and short sequences. Rows follow processing order."),
                count, field("Spacing", spacing), resize,
                note("Enlarge small previews and minimize cards without a preview. Keep larger previews."),
                group, note("Group adjacent steps in the same category that share an input or a connection. Existing groups stay intact."),
                new Separator(), note("Route connections only finds clear paths around steps. Positions, sizes and groups stay fixed. Undo restores the previous paths."));
        form.setPrefWidth(420);
        form.setPadding(new Insets(0,4,2,4));
        var pane = dialog.getDialogPane();
        pane.setContent(form);
        var apply = new ButtonType("Arrange",ButtonBar.ButtonData.OK_DONE);
        var route = new ButtonType("Route connections only", ButtonBar.ButtonData.OTHER);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,route,apply);
        pane.lookupButton(route).setId("arrange-route-only");
        pane.lookupButton(apply).setId("arrange-apply");
        dialog.setResultConverter(action -> action == apply || action == route ?
                new Options(layout.getValue(),limit.getValue(),spacing.getValue(),resize.isSelected(),
                        group.isSelected(),action == route) : null);
        return dialog.showAndWait();
    }

    static List<CanvasLayout.Group> groupRelated(Workflow graph) {
        var groups = new ArrayList<>(graph.editor().groups());
        var taken = new HashSet<String>();
        groups.forEach(g -> taken.addAll(g.members()));
        var inputs = new HashMap<String,Set<String>>();
        for (var link : graph.links()) inputs.computeIfAbsent(link.target(),k -> new HashSet<>()).add(link.source());
        var members = new ArrayList<String>();
        String category = "";
        for (var id : graph.layoutOrder()) {
            var step = graph.step(id);
            boolean skip = step.kind().isSource() || step.bypass() || taken.contains(id);
            var parents = inputs.getOrDefault(id, Set.of());
            if (!members.isEmpty() && (skip || !category.equals(step.kind().category()) || members.size() == 40 ||
                    members.stream().noneMatch(prior -> parents.contains(prior)
                            || !Collections.disjoint(parents,inputs.getOrDefault(prior,Set.of()))))) {
                append(groups, members, category);
                members.clear();
            }
            if (!skip) {
                members.add(id);
                category = step.kind().category();
            }
        }
        append(groups, members, category);
        return groups;
    }

    private static void append(List<CanvasLayout.Group> groups,List<String> members,String category) {
        if (members.size()<2) return;
        String label = switch (category) {
            case "prepare" -> "Image preparation";
            case "segment" -> "Segmentation";
            case "measure" -> "Measurements";
            case "script" -> "Scripts";
            case "analysis" -> "Analysis";
            case "export" -> "Export";
            default -> "Steps";
        };
        var used = new HashSet<String>();
        groups.forEach(g -> used.add(g.title()));
        String title=label;
        for (int i=2;used.contains(title);i++) title=label+" "+i;
        groups.add(new CanvasLayout.Group(title,members,false));
    }
    private AutoArrangeDialog() {}
}
