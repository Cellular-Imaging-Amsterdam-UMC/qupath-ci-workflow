package qupath.ext.ciworkflow;

import javafx.animation.PauseTransition;
import javafx.beans.InvalidationListener;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import qupath.lib.gui.prefs.PathPrefs;

final class WorkflowWindowSize {
    private static final double DEFAULT_WIDTH = 1210;
    private static final double DEFAULT_HEIGHT = 690;
    private static final javafx.beans.property.DoubleProperty WIDTH = PathPrefs.createPersistentPreference("ciWorkflow.windowWidth", -1.0);
    private static final javafx.beans.property.DoubleProperty HEIGHT = PathPrefs.createPersistentPreference("ciWorkflow.windowHeight", -1.0);

    static void remember(Stage window, Window owner) {
        var visible = Screen.getScreensForRectangle(owner.getX(), owner.getY(),
                        Math.max(1, owner.getWidth()), Math.max(1, owner.getHeight()))
                .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
        if (WIDTH.get() > 0 && HEIGHT.get() > 0) {
            window.setWidth(fit(WIDTH.get(), DEFAULT_WIDTH, window.getMinWidth(), visible.getWidth()));
            window.setHeight(fit(HEIGHT.get(), DEFAULT_HEIGHT, window.getMinHeight(), visible.getHeight()));
        }

        var update = new PauseTransition(Duration.millis(250));
        Runnable persist = () -> {
            if (Boolean.TRUE.equals(window.getProperties().get("ciCompact")) || window.isIconified() || window.isMaximized() || !valid(window.getWidth()) || !valid(window.getHeight()))
                return;
            WIDTH.set(window.getWidth());
            HEIGHT.set(window.getHeight());
        };
        update.setOnFinished(event -> {
            if (window.isShowing()) persist.run();
        });
        InvalidationListener resized = unused -> {
            if (window.isShowing()) update.playFromStart();
        };
        window.widthProperty().addListener(resized);
        window.heightProperty().addListener(resized);
        window.addEventHandler(WindowEvent.WINDOW_HIDING, event -> {
            update.stop();
            persist.run();
        });
    }

    private static double fit(double saved, double fallback, double min, double available) {
        return Math.clamp(valid(saved) ? saved : fallback, min, Math.max(min, available));
    }

    private static boolean valid(double size) { return Double.isFinite(size) && size > 0; }

    private WorkflowWindowSize() {}
}
