package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;

import java.util.Locale;
import java.util.function.Supplier;

/** Settings shared by the frame and segmentation comparison measurement steps. */
final class MeasurementDialog {
    static JsonObject show(Window owner,Workflow.Kind kind,VBox fields,double fullHeight,Supplier<JsonObject> read) {
        var dialog=CiUi.<JsonObject>dialog();
        dialog.initOwner(owner);
        dialog.initModality(Modality.NONE);
        dialog.setResizable(true);
        dialog.setTitle(kind.label+" · Workflow settings");
        CiUi.stepHeader(dialog,kind.label);
        var pane=dialog.getDialogPane();
        var title=pane.getHeader();
        pane.setHeader(null);
        var help=CiUi.button("Help");
        help.setOnAction(e->QuPathGUI.openInBrowser(CiGuide.BASE+"workflow.html#step-"+
                kind.name().toLowerCase(Locale.ROOT).replace('_','-')));
        var header=new HBox(3,title,help);
        header.setPadding(new Insets(6,10,6,0));
        header.setAlignment(Pos.CENTER_LEFT);
        pane.setHeader(header);

        var bounds=owner==null?Screen.getPrimary().getVisualBounds():
                Screen.getScreensForRectangle(owner.getX(),owner.getY(),owner.getWidth(),owner.getHeight())
                        .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
        fields.setPadding(new Insets(11,14,12,14));
        var scroll=new ScrollPane(fields);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportWidth(Math.min(545,.77*bounds.getWidth()));
        scroll.setPrefViewportHeight(Math.min(fullHeight,bounds.getHeight()*.6));
        var problem=new Label();
        problem.setWrapText(true);
        problem.setMinHeight(Region.USE_PREF_SIZE);
        problem.visibleProperty().bind(problem.textProperty().isNotEmpty());
        problem.managedProperty().bind(problem.visibleProperty());
        pane.setContent(new VBox(7,scroll,problem));
        var save=new ButtonType("Save step",ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,save);
        var button=(Button)pane.lookupButton(save);
        button.setStyle("-fx-background-color:#176d64;-fx-text-fill:white;-fx-font-weight:bold;");
        button.addEventFilter(ActionEvent.ACTION,event->{
            try{pane.setUserData(read.get());}
            catch(IllegalArgumentException ex){problem.setText(ex.getMessage());event.consume();}
        });
        dialog.setResultConverter(type->type==save?(JsonObject)pane.getUserData():null);
        return dialog.showAndWait().orElse(null);
    }
    private MeasurementDialog(){}
}
