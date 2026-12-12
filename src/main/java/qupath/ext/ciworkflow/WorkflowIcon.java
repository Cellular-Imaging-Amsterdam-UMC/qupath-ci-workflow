package qupath.ext.ciworkflow;

import javafx.scene.SnapshotParameters;
import javafx.scene.canvas.Canvas;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import java.util.List;

final class WorkflowIcon {
    private static final List<Image> ICONS = List.of(draw(16), draw(32), draw(48), draw(64));

    static ImageView view(double size) {
        var view = new ImageView(ICONS.get(2));
        view.setFitWidth(size);
        view.setFitHeight(size);
        view.setPreserveRatio(true);
        return view;
    }

    static void apply(Stage stage) {
        stage.getIcons().setAll(ICONS);
        if (qupath.lib.common.GeneralTools.isWindows()) {
            Runnable applyCaption = () -> {
                if (stage.isShowing()) WindowsCaptionIcon.apply(stage.getTitle(), ICONS.get(0), ICONS.get(1));
            };
            if (stage.isShowing()) javafx.application.Platform.runLater(applyCaption);
            else stage.addEventHandler(javafx.stage.WindowEvent.WINDOW_SHOWN,
                    event -> javafx.application.Platform.runLater(applyCaption));
        }
    }

    private static Image draw(int size) {
        var canvas = new Canvas(size, size);
        var g = canvas.getGraphicsContext2D();
        g.scale(size / 32., size / 32.);
        g.setFill(Color.web("#176d64"));
        g.fillRoundRect(0, 0, 32, 32, 9, 9);
        g.setStroke(Color.web("#c1f2de"));
        g.setLineWidth(1.7);
        g.strokeLine(9, 16, 16, 16);
        g.strokeLine(16, 8, 16, 24);
        g.strokeLine(16, 8, 23, 8);
        g.strokeLine(16, 24, 23, 24);
        g.setFill(Color.web("#def8ed"));
        for (var point : new int[][]{{6,13},{21,5},{21,21}})
            g.fillRoundRect(point[0], point[1], 6, 6, 2, 2);
        var transparent = new SnapshotParameters();
        transparent.setFill(Color.TRANSPARENT);
        return canvas.snapshot(transparent, null);
    }

    private WorkflowIcon() {}
}
