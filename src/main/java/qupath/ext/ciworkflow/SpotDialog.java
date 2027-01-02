package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Window;
import qupath.lib.images.ImageData;
import java.awt.image.BufferedImage;
import java.util.*;
import java.util.function.Supplier;

final class SpotDialog {
    static JsonObject show(Window owner,ImageData<BufferedImage> sample,JsonObject config,boolean tracking){
        return show(owner,sample,config,tracking,m->new SpotTimeline(m.count,m.initial));
    }

    static JsonObject show(Window owner,ImageData<BufferedImage> sample,JsonObject config,boolean tracking,
                           java.util.function.Function<SpotFrames,SpotTimeline> link){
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
        var player=new SpotPlayer(sample,tracking,read,link);
        if(sample!=null)controls.forEach((key,input)->input.textProperty().addListener((o,b,a)->
                player.edited(key.equals("previewFrame")||key.equals("frames"))));
        var hint=new Label(tracking?"A new run replaces links and trails for this spot set.":"A new run replaces detections and trails for this spot set.");
        hint.setWrapText(true);
        body.getChildren().addAll(caption,grid,hint);
        try{return MeasurementDialog.show(owner,kind,body,tracking?555:475,read,player.panel);}
        finally{player.close();}
    }
    private SpotDialog(){}
}
