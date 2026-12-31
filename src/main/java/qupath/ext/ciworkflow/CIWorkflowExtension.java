package qupath.ext.ciworkflow;

import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

public final class CIWorkflowExtension implements QuPathExtension {
    private WorkflowWindow window;

    @Override public void installExtension(QuPathGUI qupath) {
        var menu = qupath.getMenu("Extensions>CI Workflow", true);
        var icon = new javafx.scene.control.Label("↳");
        icon.setStyle("-fx-background-color: #176d64; -fx-text-fill: white; -fx-font-weight: bold; -fx-padding: 1 4; -fx-background-radius: 3;");
        menu.setGraphic(icon);
        var action = CiUi.item("Open Workflow…");
        action.setOnAction(event -> {
            if (window == null) window = new WorkflowWindow(qupath);
            window.show();
        });
        var recover = CiUi.item("Recover workflow window");
        recover.setId("ci-workflow-recover");
        recover.setAccelerator(javafx.scene.input.KeyCombination.keyCombination("Shortcut+Shift+F5"));
        recover.setOnAction(event -> {
            if (window == null) action.fire();
            else window.recoverWindow();
        });
        menu.getItems().addAll(action,recover);
        CiGuide.install(qupath, menu);
        QuickAccess.install(qupath, action);
    }

    @Override public String getName() { return "CI Workflow"; }
    @Override public String getDescription() { return "Connect and run CI extensions on QuPath project images."; }
    @Override public Version getQuPathVersion() { return Version.parse("0.7.0"); }
}
