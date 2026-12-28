package qupath.ext.ciworkflow;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.*;
import javafx.util.StringConverter;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.projects.Project;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** One export per dialog. Run loading and image reads stay off the JavaFX thread. */
final class AnimationDialog {
    private final Stage stage=new Stage();
    private final Project<BufferedImage> project;
    private final String filename;
    private final ComboBox<Path> runs=new ComboBox<>();
    private final ComboBox<AnimationRun.Input> image=new ComboBox<>();
    private final TextField search=new TextField(),title=new TextField();
    private final TextArea credit=new TextArea();
    private final Label perGroupLabel=new Label("Fields per well");
    private final CheckBox groups=new CheckBox("Include other project images by group");
    private final CheckBox plate=new CheckBox("Plate overview and template");
    private final CheckBox results=new CheckBox("Plots, images and movies"),tables=new CheckBox("Data charts and table excerpts");
    private final ComboBox<Integer> fieldsPerWell=new ComboBox<>();
    private final ComboBox<Integer> extraResolution=new ComboBox<>();
    private final Label fieldCount=new Label(),estimate=new Label();
    private final javafx.animation.PauseTransition debounce=new javafx.animation.PauseTransition(javafx.util.Duration.millis(350));
    private final java.util.concurrent.ExecutorService estimates=java.util.concurrent.Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("ci-animation-size").factory());
    private volatile int estimateRevision;
    private List<Integer> wellCounts=List.of();
    private final ComboBox<Integer> resolution=new ComboBox<>(),frames=new ComboBox<>();
    private final Label status=new Label(),source=new Label(),scope=new Label();
    private final ProgressBar busy=new ProgressBar();
    private final Button save=CiUi.button("Export HTML…"),cancel=CiUi.button("Close"),open=CiUi.button("Open HTML");
    private final VBox body=new VBox(12),scripts=new VBox(10);
    private final TitledPane details=new TitledPane("Script explanations",scripts);
    private final Map<String,TextArea> edits=new LinkedHashMap<>();
    private final AtomicBoolean stopped=new AtomicBoolean();
    private AnimationRun current;
    private int revision;
    private Path exported;
    private boolean exporting,estimating;

    AnimationDialog(Stage owner,Project<BufferedImage> project,String filename,List<Path> folders,Path viewed){
        this.project=project;this.filename=filename;
        stage.initOwner(owner);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setTitle("Export animated workflow");
        WorkflowIcon.apply(stage);
        var heading=new Label("Export animated workflow",WorkflowIcon.view(30));
        heading.setStyle("-fx-font-size:1.35em;-fx-font-weight:bold;");
        var help=CiUi.button("Help");
        help.setOnAction(e->QuPathGUI.openInBrowser(CiGuide.BASE+"workflow.html#animated-export"));
        var top=new HBox(12,heading,spacer(),help);top.setAlignment(Pos.CENTER_LEFT);
        top.setPadding(new Insets(14,18,14,18));
        runs.setId("animation-run");image.setId("animation-image");save.setId("animation-save");
        search.setId("animation-search");title.setId("animation-title");
        runs.setConverter(new StringConverter<>(){
            public String toString(Path p){
                if(p==null)return "";
                return p.getFileName().toString().replace('_',' ')+(p.equals(viewed)?"  ·  Viewing":"");
            }
            public Path fromString(String value){return null;}
        });
        runs.getItems().setAll(folders);
        runs.valueProperty().addListener((o,b,a)->load(a));
        title.setText(WorkflowRunDirectory.name(filename));
        credit.setPromptText("Optional source, licence or presenter");
        credit.setPrefRowCount(2);credit.setWrapText(true);
        var cite=CiUi.button("Use image description");
        cite.setId("animation-credit");
        cite.setTooltip(new Tooltip("Copy the selected image description. Review it for private information before exporting."));
        cite.setDisable(true);
        cite.setOnAction(e->{
            var selected=image.getValue();
            if(selected!=null)credit.setText(current.entry(selected.ref()).getDescription());
        });
        var label=new Label("Credits");label.setStyle("-fx-font-weight:bold;");label.setLabelFor(credit);
        var attribution=new HBox(6,label,spacer(),cite);attribution.setAlignment(Pos.CENTER_LEFT);
        search.setPromptText("Find an image, plate, well or field…");
        search.textProperty().addListener((o,b,a)->filter());
        image.valueProperty().addListener((o,b,a)->{
            save.setDisable(a==null||exporting);
            boolean hcs=a!=null&&current.graph.step(a.step()).kind()==Workflow.Kind.HCS_PLATE;
            plate.setVisible(hcs);
            boolean many=a!=null&&current.graph.step(a.step()).kind()==Workflow.Kind.INPUT&&current.inputs.stream()
                    .filter(i->i.step().equals(a.step())).count()>1;
            groups.setVisible(many);
            if(many){
                wellCounts=AnimationCohort.counts(current,a);
                configureFields();
            }
            perGroupLabel.setText(many?"Images per group":"Fields per well");
            if(!many)wellCounts=hcs?AnimationPlate.counts(current,a):List.of();
            if(hcs)configureFields();
            if(a!=null)scope.setText((hcs?"The plate map includes other wells. ":"")+
                    (hcs||current.inputs.size()>1?"The chosen input changes the replay only. Analysis results keep their original scope. ":"")+
                    "Check image names, group labels and results before sharing. Original scripts are excluded.");
            var entry=a==null?null:current.entry(a.ref());
            cite.setDisable(entry==null||entry.getDescription()==null||entry.getDescription().isBlank());
            if(a!=null)open.setVisible(false);
            scheduleEstimate();
        });
        resolution.getItems().addAll(640,960,1440,2048);resolution.setValue(1440);
        resolution.setId("animation-resolution");
        resolution.setTooltip(new Tooltip("Maximum longest side of the starting image or field. Smaller images keep their original resolution."));
        extraResolution.setId("animation-extra-resolution");
        extraResolution.getItems().addAll(0,256,320,480,512,640,768,960,1024,1200,1440,2048);
        extraResolution.setValue(0);
        extraResolution.setConverter(new StringConverter<>(){
            public String toString(Integer n){return n==null||n==0?"Automatic":n.toString();}
            public Integer fromString(String value){return extraResolution.getValue();}
        });
        extraResolution.setTooltip(new Tooltip("Maximum longest side for each additional image or field. Automatic starts at the main size and may reduce resolution or frames to fit."));
        groups.setId("animation-groups");
        groups.setVisible(false);
        groups.managedProperty().bind(groups.visibleProperty());
        groups.setTooltip(new Tooltip("Embed additional image names, group and replicate labels, images and overlays. Existing analysis results keep their original scope."));
        plate.setId("animation-plate");
        plate.setSelected(true);
        plate.setVisible(false);
        plate.managedProperty().bind(plate.visibleProperty());
        plate.setTooltip(new Tooltip("Add a plate map with playable fields and the saved condition codes."));
        fieldsPerWell.setId("animation-fields-per-well");
        fieldsPerWell.setPrefWidth(165);
        fieldsPerWell.setValue(1);
        fieldsPerWell.setConverter(new StringConverter<>(){
            public String toString(Integer n){
                if(n==null || n==1)return "1 · Compact";
                if(!fieldsPerWell.getItems().isEmpty() && n.equals(fieldsPerWell.getItems().getLast()))return "All · up to "+n;
                return "Up to "+n;
            }
            public Integer fromString(String value){return fieldsPerWell.getValue();}
        });
        fieldCount.setWrapText(true);
        perGroupLabel.setLabelFor(fieldsPerWell);
        perGroupLabel.setStyle("-fx-font-weight:bold;");
        var perWell=new VBox(4,perGroupLabel,fieldsPerWell);
        var extra=field("Additional images (px)",extraResolution);
        var fieldRow=new HBox(12,perWell,extra);
        var fieldOptions=new VBox(7,fieldRow,fieldCount);
        perWell.visibleProperty().bind(fieldsPerWell.visibleProperty());
        extra.visibleProperty().bind(extraResolution.visibleProperty());
        for(var control:List.of(perWell,extra)){
            control.managedProperty().bind(control.visibleProperty());
            HBox.setHgrow(control,Priority.ALWAYS);
        }
        fieldsPerWell.visibleProperty().bind(plate.visibleProperty().and(plate.selectedProperty()).or(groups.visibleProperty().and(groups.selectedProperty()))
                .and(javafx.beans.binding.Bindings.size(fieldsPerWell.getItems()).greaterThan(1)));
        fieldOptions.visibleProperty().bind(plate.visibleProperty().and(plate.selectedProperty()).or(groups.visibleProperty().and(groups.selectedProperty()))
                .and(fieldsPerWell.visibleProperty().or(extraResolution.visibleProperty())));
        fieldOptions.managedProperty().bind(fieldOptions.visibleProperty());
        frames.getItems().addAll(10,24,60,120,240,360);frames.setValue(24);
        frames.setTooltip(new Tooltip("Evenly sample long series, including the first and last frame."));
        frames.setId("animation-frames");
        results.setId("animation-results");tables.setId("animation-tables");
        for(var box:List.of(runs,image,resolution,frames,extraResolution,fieldsPerWell))box.setMaxWidth(Double.MAX_VALUE);
        var options=new HBox(12,field("Longest side (px)",resolution),field("Frames per series",frames));
        options.getChildren().forEach(n->HBox.setHgrow(n,Priority.ALWAYS));
        results.setSelected(true);tables.setSelected(true);tables.disableProperty().bind(results.selectedProperty().not());
        scope.setWrapText(true);scope.setStyle("-fx-padding:9;-fx-background-color:rgba(38,161,136,0.12);-fx-background-radius:6;");
        source.setWrapText(true);
        details.setAnimated(false);details.setExpanded(false);
        details.managedProperty().bind(details.visibleProperty());
        body.getChildren().addAll(field("Saved run",runs),source,field("Starting image or plate field",search),image,
                field("Presentation title",title),attribution,credit,options,new FlowPane(16,6,results,tables),plate,groups,fieldOptions,scope,details);
        body.setPadding(new Insets(12,18,14,18));body.setFillWidth(true);
        var scroll=new ScrollPane(body);
        details.expandedProperty().addListener((o,b,expanded)->{
            if(expanded)Platform.runLater(()->scroll.setVvalue(1));
        });
        scroll.setFitToWidth(true);scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        status.setWrapText(true);status.setMaxWidth(Double.MAX_VALUE);status.setId("animation-status");
        busy.setMaxWidth(Double.MAX_VALUE);busy.setPrefHeight(5);
        var actions=new HBox(9,open,spacer(),cancel,save);actions.setAlignment(Pos.CENTER_RIGHT);
        open.managedProperty().bind(open.visibleProperty());open.setVisible(false);
        open.setOnAction(e->{if(exported!=null)QuPathGUI.openInBrowser(exported.toUri().toString());});
        save.setStyle("-fx-background-color:#176d64;-fx-text-fill:white;-fx-font-weight:bold;");
        save.setDisable(true);
        save.setOnAction(e->chooseFile());
        cancel.setCancelButton(true);
        cancel.setOnAction(e->{if(exporting){stopped.set(true);status.setText("Stopping…");}else stage.close();});
        estimate.setId("animation-estimate");estimate.setWrapText(true);
        estimate.managedProperty().bind(estimate.visibleProperty());estimate.setVisible(false);
        estimate.setTooltip(new Tooltip("Based on encoded samples of the saved images, overlays and selected results. File size may vary between fields and frames."));
        debounce.setOnFinished(e->requestEstimate());
        for(var value:List.of(resolution.valueProperty(),frames.valueProperty(),fieldsPerWell.valueProperty(),
                extraResolution.valueProperty(),plate.selectedProperty(),groups.selectedProperty(),results.selectedProperty(),
                tables.selectedProperty(),title.textProperty(),credit.textProperty())){
            value.addListener((o,b,a)->scheduleEstimate());
        }
        var footer=new VBox(8,busy,estimate,status,actions);footer.setPadding(new Insets(10,18,14,18));
        var root=new BorderPane(scroll,top,null,footer,null);
        var screens=Screen.getScreensForRectangle(owner.getX(),owner.getY(),owner.getWidth(),owner.getHeight());
        var bounds=(screens.isEmpty()?Screen.getPrimary():screens.getFirst()).getVisualBounds();
        stage.setScene(new Scene(root,Math.min(640,bounds.getWidth()*.9),Math.min(880,bounds.getHeight()*.85)));
        stage.setMinWidth(Math.min(475,bounds.getWidth()*.8));stage.setMinHeight(420);
        stage.setOnHidden(e->{revision++;stopEstimate();estimates.shutdown();stopped.set(true);});
        stage.show();
        runs.setValue(viewed!=null && folders.contains(viewed)?viewed:folders.getFirst());
    }

    private static Region spacer(){
        var region=new Region();HBox.setHgrow(region,Priority.ALWAYS);return region;
    }
    private static VBox field(String name,Control input){
        var label=new Label(name);label.setLabelFor(input);label.setStyle("-fx-font-weight:bold;");
        return new VBox(4,label,input);
    }
    private void configureFields(){
        int max=wellCounts.stream().mapToInt(Integer::intValue).max().orElse(1);
        int selected=Objects.requireNonNullElse(fieldsPerWell.getValue(),1);
        var choices=new ArrayList<Integer>();
        for(int i=1;i<=Math.min(max,25);i++)choices.add(i);
        if(max>25)choices.add(max);
        fieldsPerWell.getItems().setAll(choices);
        fieldsPerWell.setValue(choices.contains(selected)?selected:1);
        updateFieldCount();
    }

    private void updateFieldCount(){
        int limit=Objects.requireNonNullElse(fieldsPerWell.getValue(),1);
        int total=wellCounts.stream().mapToInt(n->Math.min(limit,n)).sum();
        boolean grouped=groups.isVisible() && groups.isSelected();
        extraResolution.setVisible((plate.isVisible() && plate.isSelected() || grouped) && total>1);
        if(grouped){
            fieldCount.setText(total+" images in "+wellCounts.size()+" groups. Includes names and available replicate IDs. For older runs, check current project labels before sharing.");
            return;
        }
        fieldCount.setText(total+" field"+(total==1?"":"s")+" across "+wellCounts.size()+(wellCounts.size()==1?" well. ":" wells. ")+
                (total==1?"":extraResolution.getValue()==0?"Automatic may reduce extra field size and frames to fit.":
                "Only the starting field uses the main resolution."));
    }

    private void filter(){
        image.getItems().clear();
        if(current==null)return;
        String q=search.getText().strip().toLowerCase(Locale.ROOT);
        image.getItems().setAll(current.inputs.stream().filter(v->v.toString().toLowerCase(Locale.ROOT).contains(q)).toList());
        if(!image.getItems().isEmpty())image.getSelectionModel().selectFirst();
        else image.setPromptText("No matching input");
    }
    private void load(Path path){
        int request=++revision;
        current=null;groups.setSelected(false);stopEstimate();fieldsPerWell.setValue(1);extraResolution.setValue(0);search.clear();filter();source.setText("");scope.setText("");
        edits.clear();scripts.getChildren().clear();details.setVisible(false);
        save.setDisable(true);open.setVisible(false);
        busy.setProgress(-1);status.setText("Reading saved run…");
        Thread.ofPlatform().daemon().name("ci-animation-index").start(()->{
            try{
                var snapshot=new AnimationRun(project,filename,path);
                var suggestions=AnimationExport.scripts(snapshot.graph);
                Platform.runLater(()->{
                    if(request!=revision)return;
                    current=snapshot;filter();
                    int count=current.inputs.size();
                    source.setText(snapshot.analysisOnly?"Analysis-only run · archived results without original processing.":count+" recorded input"+(count==1?"":"s")+(snapshot.legacy?
                        " · Older run. Available object overlays are reconstructed from current project data.":" · Saved workflow and recorded step references."));
                    if(!suggestions.isEmpty()){
                        var note=new Label("Review these suggested outlines. Edit one instruction per line or clear the text to omit it. Changes apply to this export only.");
                        note.setWrapText(true);scripts.getChildren().add(note);
                        suggestions.forEach((id,outline)->{
                            var box=new TextArea(outline);box.setPrefRowCount(5);box.setWrapText(true);
                            box.setId("animation-script-"+id);
                            box.textProperty().addListener((o,b,a)->scheduleEstimate());
                            scripts.getChildren().add(field(current.graph.step(id).kind().label+" · "+id,box));edits.put(id,box);
                        });
                        details.setText("Review pseudocode ("+edits.size()+")");details.setVisible(true);
                    }
                    busy.setProgress(0);status.setText("One self-contained HTML file. Playback works offline.");
                });
            }catch(Exception e){Platform.runLater(()->{if(request==revision){busy.setProgress(0);status.setText(message(e));}});}
        });
    }
    private static String message(Throwable t){return Objects.toString(t.getMessage(),"Export unavailable.");}
    private void chooseFile(){
        if(current==null||image.getValue()==null||exporting)return;
        var chooser=new FileChooser();
        chooser.setTitle("Export animated workflow");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("HTML presentation","*.html"));
        chooser.setInitialDirectory(project.getPath().getParent().toFile());
        chooser.setInitialFileName(WorkflowRunDirectory.name(title.getText())+" - "+image.getValue().ref().id()+".html");
        var file=chooser.showSaveDialog(stage);
        if(file==null)return;
        var dest=file.toPath();
        if(!file.getName().toLowerCase(Locale.ROOT).endsWith(".html")){
            dest=dest.resolveSibling(file.getName()+".html");
            if(Files.exists(dest)){status.setText("Choose the existing .html file explicitly to replace it.");return;}
        }
        export(dest);
    }

    private void stopEstimate(){
        estimateRevision++;
        debounce.stop();
        estimating=false;
        estimate.setVisible(false);
    }
    private void scheduleEstimate(){
        stopEstimate();
        updateFieldCount();
        if(current==null || image.getValue()==null || exporting || estimates.isShutdown())return;
        showEstimate("Estimating HTML size…",false);
        estimating=true;
        debounce.playFromStart();
    }
    private void showEstimate(String text,boolean warn){
        estimating=false;
        estimate.setStyle("-fx-font-weight:bold;-fx-padding:6 9;-fx-background-radius:5;-fx-background-color:"+
                (warn?"rgba(230,150,30,0.27)":"rgba(38,161,136,0.16)")+";");
        estimate.setText(text);estimate.setVisible(true);
    }
    private void requestEstimate(){
        int request=estimateRevision;
        var snapshot=current;
        var picked=image.getValue();
        if(snapshot==null || picked==null || exporting || estimates.isShutdown())return;
        var config=options();
        if(config==null){stopEstimate();return;}
        estimates.execute(()->{
            if(request!=estimateRevision)return;
            try{
                var result=new AnimationExport(snapshot,picked,config,()->request!=estimateRevision,s->{}).estimate();
                String size="Estimated HTML  ≈ "+AnimationExport.fileSize(result.htmlBytes());
                String warning=result.overBudget()?"  ·  May exceed the media limit. Choose fewer images or frames, or reduce resolution.":"";
                Platform.runLater(()->{if(request==estimateRevision)showEstimate(size+warning,result.overBudget());});
            }catch(Exception|LinkageError e){
                Platform.runLater(()->{if(request==estimateRevision)showEstimate(e instanceof AnimationFrames.Full?
                        "Media limit reached. Reduce the size or frame count.":"HTML estimate unavailable for this selection.",true);});
            }
        });
    }

    private AnimationExport.Options options(){
        var text=new LinkedHashMap<String,String>();
        for(var edit:edits.entrySet()){
            var value=edit.getValue().getText().strip();
            if(value.length()>3000||value.lines().count()>36||value.lines().anyMatch(l->l.length()>150)){
                status.setText("Use up to 36 short lines per script, with at most 150 characters per line.");return null;
            }
            if(!value.isBlank())text.put(edit.getKey(),value);
        }
        return new AnimationExport.Options(title.getText().isBlank()?current.name:title.getText().strip(),
                credit.getText().strip(),resolution.getValue(),frames.getValue(),results.isSelected(),results.isSelected()&&tables.isSelected(),text,plate.isSelected() && plate.isVisible(),
                fieldsPerWell.isVisible()?fieldsPerWell.getValue():1,extraResolution.isVisible()?extraResolution.getValue():0,groups.isVisible()&&groups.isSelected());
    }

    void export(Path destination){
        var config=options();
        if(config==null)return;
        boolean pending=estimating;
        if(pending)stopEstimate();
        var picked=image.getValue();
        var snapshot=current;
        save.setDisable(true);open.setVisible(false);body.setDisable(true);exporting=true;
        stopped.set(false);cancel.setText("Stop");busy.setProgress(-1);status.setText("Preparing presentation…");
        Thread.ofPlatform().daemon().name("ci-animation-export").start(()->{
            try{
                var exporter=new AnimationExport(snapshot,picked,config,stopped::get,
                    label->Platform.runLater(()->{if(!stopped.get())status.setText(label);}));
                var report=exporter.write(destination);
                String actual=AnimationExport.fileSize(Files.size(destination));
                Platform.runLater(()->{
                    exported=destination;open.setVisible(true);
                    status.setText("Saved "+actual+" · "+report.slides()+" scenes · "+destination.getFileName()+
                            (report.warnings().isEmpty()?"":" · "+report.warnings().size()+" notes in About. "+report.warnings().getFirst()));
                });
            }catch(Exception|LinkageError e){Platform.runLater(()->status.setText(stopped.get()?"Export cancelled.":message(e)));}
            finally{Platform.runLater(()->{
                exporting=false;body.setDisable(false);cancel.setText("Close");save.setDisable(false);busy.setProgress(0);
                if(pending)scheduleEstimate();
            });}
        });
    }
}
