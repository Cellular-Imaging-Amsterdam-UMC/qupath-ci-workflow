package qupath.ext.ciworkflow;

import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import qupath.lib.gui.QuPathGUI;
import java.util.List;

/** Rebuild the shortcuts from installed menu items, including dynamic submenus. */
final class QuickAccess {
    static void install(QuPathGUI gui, MenuItem open) {
        var flow = new Button("", WorkflowIcon.view(20));
        flow.setId("ci-quick-workflow");
        flow.setAccessibleText("CI Workflow");
        flow.setTooltip(new Tooltip("CI Workflow"));
        flow.setOnAction(e -> open.fire());
        var tools = new MenuButton("", gridIcon());
        tools.setId("ci-quick-extensions");
        tools.setAccessibleText("CI Extensions");
        tools.setTooltip(new Tooltip("CI Extensions"));
        tools.getItems().add(new MenuItem("CI Extensions"));
        tools.setOnShowing(e -> populate(gui, tools.getItems()));
        gui.getToolBar().getItems().addAll(flow,tools);
    }

    private static javafx.scene.Node gridIcon() {
        var grid = new javafx.scene.canvas.Canvas(20,20);
        var g = grid.getGraphicsContext2D();
        g.setFill(javafx.scene.paint.Color.web("#176d64"));
        g.fillRoundRect(0,0,20,20,6,6);
        g.setFill(javafx.scene.paint.Color.web("#c7f5de"));
        for (int x : new int[]{4,11}) for (int y : new int[]{4,11}) {
            if (x==11 && y==4) g.fillOval(x,y,5,5);
            else g.fillRoundRect(x,y,5,5,1.5,1.5);
        }
        grid.setMouseTransparent(true);
        return grid;
    }

    private static void populate(QuPathGUI gui, List<MenuItem> items) {
        items.clear();
        for (var item : gui.getMenu("Extensions",true).getItems()) {
            if (item instanceof Menu m && (m.getProperties().containsKey("ci.guide")
                    || m.getText()!=null && m.getText().startsWith("CI "))) items.add(copy(m));
        }
    }

    private static MenuItem copy(MenuItem item) {
        if (item instanceof SeparatorMenuItem) return new SeparatorMenuItem();
        MenuItem result;
        if (item instanceof Menu parent) {
            var child = new Menu(parent.getText());
            child.getItems().add(new MenuItem("…"));
            child.setOnShowing(e -> {
                if (parent.getOnShowing()!=null)
                    parent.getOnShowing().handle(new javafx.event.Event(parent,parent,Menu.ON_SHOWING));
                child.getItems().setAll(parent.getItems().stream().filter(MenuItem::isVisible)
                        .map(QuickAccess::copy).toList());
            });
            result = child;
        } else {
            result = new MenuItem(item.getText());
            result.setOnAction(e -> { if (!item.isDisable()) item.fire(); });
        }
        result.setDisable(item.isDisable());
        if (item.getGraphic() instanceof ImageView icon) {
            var image=new ImageView(icon.getImage());
            image.setFitWidth(17); image.setFitHeight(17);
            result.setGraphic(image);
        } else if (item.getGraphic() instanceof Label label) {
            var badge = new Label(label.getText());
            badge.setStyle(label.getStyle());
            result.setGraphic(badge);
        } else result.setGraphic(CiUi.iconFor(item.getText()));
        return result;
    }
}
