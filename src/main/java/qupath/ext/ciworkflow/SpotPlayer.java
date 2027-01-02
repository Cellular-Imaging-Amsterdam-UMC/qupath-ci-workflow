package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import qupath.lib.images.ImageData;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Function;

/** Settings-only playback. All mutable player state belongs to the FX thread. */
final class SpotPlayer implements AutoCloseable {
    private final Button preview=CiUi.button("Preview");
    private final Button play=new Button();
    private final Label status=new Label(),position=new Label();
    private final Slider time=new Slider(1,1,1);
    private final ImageView image=new ImageView();
    private final Function<SpotFrames,SpotTimeline> link;
    private SpotTimeline timeline;
    private final boolean tracking;
    private SpotFrames movie;
    private AtomicBoolean stop;
    private int wanted=-1,shown=-1;
    private boolean loading,playing,updating,startEdited;
    final VBox panel;

    SpotPlayer(ImageData<BufferedImage> sample,boolean tracking,Supplier<JsonObject> read,Function<SpotFrames,SpotTimeline> link){
        this.link=link;
        this.tracking=tracking;
        preview.setId("spot-preview");
        preview.setDisable(sample==null);
        play.setId("spot-play");
        play.setDisable(true);
        time.setId("spot-time");
        time.setAccessibleText("Preview time point");
        time.setBlockIncrement(1);
        time.setDisable(true);
        time.setMinWidth(55);
        HBox.setHgrow(time,Priority.ALWAYS);
        position.setId("spot-position");
        position.setMinWidth(74);
        position.setAlignment(Pos.CENTER_RIGHT);
        position.setStyle("-fx-font-family:monospace;");
        status.setId("spot-status");
        status.setWrapText(true);
        status.setMinHeight(44);
        status.setText(sample==null?"Open a movie to preview.":"Preview computes the selected frames on a private copy.");
        image.setId("spot-image");
        image.setPreserveRatio(true);
        var empty=new Label("Choose Preview to inspect the movie");
        empty.setStyle("-fx-text-fill:#bdd6d3;");
        empty.visibleProperty().bind(image.imageProperty().isNull());
        var picture=new StackPane(image,empty);
        picture.setMinSize(140,145);
        picture.setPrefSize(436,380);
        picture.setStyle("-fx-background-color:#091313; -fx-background-radius:6;");
        image.fitWidthProperty().bind(picture.widthProperty());
        image.fitHeightProperty().bind(picture.heightProperty());
        var nav=new HBox(8,play,time,position);
        nav.setAlignment(Pos.CENTER_LEFT);
        var bar=new HBox(10,preview,status);
        bar.setAlignment(Pos.CENTER_LEFT);
        panel=new VBox(10,bar,picture,nav);
        panel.setPadding(new Insets(10,14,12,8));
        panel.setMinWidth(270);
        VBox.setVgrow(picture,Priority.ALWAYS);
        play.setMinWidth(75);
        setPlaying(false);
        play.setOnAction(e->{if(playing)timeline.pause();else timeline.play();});
        time.setOnMousePressed(e->{if(timeline!=null)timeline.pause();});
        time.setOnKeyPressed(e->{if(timeline!=null)timeline.pause();});
        time.valueProperty().addListener((o,old,value)->{
            if(!updating && timeline!=null)timeline.seek((int)Math.round(value.doubleValue())-1);
        });
        preview.setOnAction(e->{
            try{prepare(sample,WorkflowSpots.settings(read.get(),tracking));}
            catch(IllegalArgumentException ex){status.setText(ex.getMessage());}
        });
    }

    private void setPlaying(boolean value){
        playing=value;
        play.setText(value?"Ⅱ  Pause":"▶  Play");
        play.setAccessibleText(value?"Pause preview":"Play preview");
    }

    boolean showing(int frame){return !loading && shown==frame;}

    void follow(SpotTimeline.State state){
        setPlaying(state.playing());
        updating=true;
        time.setValue(state.frame()+1);
        updating=false;
        seek(state.frame());
    }

    private void prepare(ImageData<BufferedImage> sample,JsonObject cfg){
        reset();
        var flag=new AtomicBoolean();
        stop=flag;
        preview.setDisable(true);
        String action=tracking?"Linking spots":"Detecting spots";
        status.setText(action+"…");
        Thread.ofVirtual().name("ci-spot-prepare").start(()->{
            try{
                var next=SpotFrames.calculate(sample,cfg,flag::get,f->Platform.runLater(()->{
                    if(!flag.get())status.setText(action+" · "+Math.round(f*100)+"%");
                }));
                Platform.runLater(()->{
                    if(flag.get()){next.close();return;}
                    movie=next;
                    updating=true;
                    time.setMax(next.count);
                    updating=false;
                    timeline=link.apply(next);
                    if(startEdited)timeline.seek(next.initial);
                    else if(wanted>=0)timeline.seek(Math.min(wanted,next.count-1));
                    startEdited=false;
                    timeline.join(this);
                });
            }catch(Exception|LinkageError ex){fail(flag,ex);}
        });
    }

    private void seek(int t){
        wanted=t;
        if(loading || movie==null)return;
        if(shown==t){timeline.schedule();return;}
        loading=true;
        var source=movie;
        var flag=stop;
        Thread.ofVirtual().name("ci-spot-frame").start(()->{
            try{
                var result=source.read(t);
                var bitmap=new Image(new ByteArrayInputStream(result.bytes()));
                if(bitmap.isError())throw bitmap.getException();
                Platform.runLater(()->{
                    if(flag.get())return;
                    loading=false;
                    if(wanted!=t){seek(wanted);return;}
                    image.setImage(bitmap);
                    shown=t;
                    position.setText((t+1)+" / "+source.count);
                    status.setText(result.caption());
                    play.setDisable(source.count<2);
                    time.setDisable(source.count<2);
                    preview.setDisable(false);
                    timeline.schedule();
                });
            }catch(Exception|LinkageError ex){fail(flag,ex);}
        });
    }

    private void fail(AtomicBoolean flag,Throwable error){
        Platform.runLater(()->{
            if(flag.get())return;
            reset();
            status.setText(error.getMessage()==null?"Preview failed. Check the movie and settings.":error.getMessage());
        });
    }

    void edited(boolean rangeChange){
        if(rangeChange){wanted=-1;startEdited=true;}
        reset();
        status.setText("Settings changed. Choose Preview to update.");
    }

    private void reset(){
        setPlaying(false);
        if(timeline!=null){timeline.leave(this);timeline=null;}
        if(stop!=null)stop.set(true);
        if(movie!=null)movie.close();
        movie=null;
        loading=false;
        shown=-1;
        preview.setDisable(false);
        play.setDisable(true);
        time.setDisable(true);
        image.setImage(null);
        position.setText("");
    }

    public void close(){reset();}
}
