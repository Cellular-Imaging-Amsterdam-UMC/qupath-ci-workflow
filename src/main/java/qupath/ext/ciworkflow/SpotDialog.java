package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.Window;
import qupath.lib.images.ImageData;
import qupath.lib.objects.PathObjects;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class SpotDialog {
    static JsonObject show(Window owner,ImageData<BufferedImage> sample,JsonObject config,boolean tracking){
        var kind=tracking?Workflow.Kind.SPOT_TRACKING:Workflow.Kind.SPOT_DETECTION;
        var options=WorkflowSpots.settings(config,tracking);
        var body=new VBox(9);
        var grid=new GridPane();
        grid.setHgap(16);grid.setVgap(5);
        var controls=new LinkedHashMap<String,TextField>();
        var caption=new Label(tracking?"Connect Spot Detection. Match the spot set, channel and frame range. Width and coverage flag tracks without deleting them.":
                "Find peaks in a difference of Gaussians (1 and 2.6 px). The 13-pixel core is compared with a local background ring.");
        caption.setWrapText(true);
        var labels=new LinkedHashMap<String,String>();
        labels.put("prefix","Spot set");
        labels.put("framePrefix","Measure Frames prefix (optional)");
        for(var f:WorkflowSpots.fields(tracking))labels.put(f.key(),f.label());
        labels.forEach((key,label)->{
            var input=new TextField(options.get(key).getAsString());
            input.setId("spot-"+key);
            input.setPrefColumnCount(14);
            var prompt=new Label(label);
            prompt.setLabelFor(input);
            grid.addRow(controls.size(),prompt,input);
            controls.put(key,input);
        });
        Supplier<JsonObject> read=()->{
            var edited=new JsonObject();
            controls.forEach((key,field)->{
                String value=field.getText().strip();
                if(key.equals("prefix")||key.equals("framePrefix"))edited.addProperty(key,value);
                else try{edited.addProperty(key,Double.parseDouble(value));}
                catch(NumberFormatException e){throw new IllegalArgumentException("Enter a number for "+labels.get(key)+".");}
            });
            var checked=WorkflowSpots.settings(edited,tracking);
            checked.remove("tracking");
            return checked;
        };
        var preview=CiUi.button("Preview");
        preview.setId("spot-preview");
        preview.setDisable(sample==null);
        var status=new Label(sample==null?"Open a movie to preview.":tracking?"Uses saved spots on a private copy.":"Tests one frame without saving objects.");
        status.setWrapText(true);
        var bar=new HBox(10,preview,status);
        bar.setAlignment(Pos.CENTER_LEFT);
        var image=new ImageView();
        image.setId("spot-image");
        image.setFitWidth(300);image.setFitHeight(245);image.setPreserveRatio(true);
        var picture=new StackPane(image);
        picture.managedProperty().bind(image.imageProperty().isNotNull());
        var stop=new AtomicBoolean();
        controls.values().forEach(c->c.textProperty().addListener((o,b,a)->{
            image.setImage(null);status.setText("Settings changed. Preview again.");
        }));
        preview.setOnAction(event->{
            try{
                var cfg=WorkflowSpots.settings(read.get(),tracking);
                int t=SpotPreview.frame(cfg,WorkflowSpots.count(sample.getServer(),cfg));
                var copy=new ImageData<>(sample.getServer());
                cfg.addProperty("framePrefix","");
                if(tracking){
                    var spots=sample.getHierarchy().getDetectionObjects().stream()
                            .filter(o->WorkflowSpots.owned(o,WorkflowSpots.prefix(cfg))&&!WorkflowSpots.trail(o))
                            .map(o->{
                                var clone=PathObjects.createDetectionObject(o.getROI(),o.getPathClass());
                                clone.getMetadata().putAll(o.getMetadata());
                                try(var m=clone.getMeasurementList()){m.putAll(o.getMeasurementList().asMap());}
                                return clone;
                            }).toList();
                    if(spots.isEmpty())throw new IllegalArgumentException("Run Spot Detection for this set before previewing links.");
                    copy.getHierarchy().addObjects(spots);
                }else{
                    cfg.addProperty("frames",1);
                    cfg.addProperty("previewFrame",1);
                    cfg.addProperty("offset",t);
                }
                preview.setDisable(true);
                grid.setDisable(true);
                status.setText(tracking?"Linking the movie…":"Finding peaks…");
                Thread.ofVirtual().start(()->{
                    try{
                        WorkflowSpots.process(copy,cfg,"preview","preview",stop::get,f->{});
                        var result=SpotPreview.draw(sample.getServer(),copy.getHierarchy().getDetectionObjects(),cfg,t,tracking?t:0,true);
                        if(!stop.get())Platform.runLater(()->{
                            image.setImage(new javafx.scene.image.Image(new ByteArrayInputStream(result.bytes())));
                            status.setText(result.caption());
                        });
                    }catch(Exception e){
                        if(!stop.get())Platform.runLater(()->status.setText(e.getMessage()));
                    }finally{Platform.runLater(()->{preview.setDisable(false);grid.setDisable(false);});}
                });
            }catch(RuntimeException e){status.setText(e.getMessage());}
        });
        var hint=new Label(tracking?"A new run replaces links and trails for this spot set.":"A new run replaces detections and trails for this spot set.");
        hint.setWrapText(true);
        body.getChildren().addAll(caption,grid,hint,bar,picture);
        try{return MeasurementDialog.show(owner,kind,body,tracking?780:665,read);}
        finally{stop.set(true);}
    }
    private SpotDialog(){}
}
