package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.web.WebView;
import javafx.stage.Stage;

import qupath.lib.gui.QuPathGUI;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

public final class WorkflowWindow {
    private final QuPathGUI gui;
    private Stage stage = new Stage();
    private final Label name = new Label("Untitled");
    private String savedName;
    private double expandedHeight;
    private boolean expandedMaximized;
    private final ToggleButton collapse=new ToggleButton();
    private Path viewedRun;
    private final MenuButton runs=new MenuButton("Runs");
    private final Button deleteRun=button("Delete run",this::deleteRun);
    private final Button currentFlow=button("Current workflow",()->returnToCurrent());
    private final Map<Stage,String> settingsWindows=new IdentityHashMap<>();
    private String configuring;
    private final Map<String,java.nio.file.Path> previousAnalysis=new LinkedHashMap<>();
    private PreviewSeries restored;
    private ScriptMeasurements savedMeasurements;
    private int opening;
    private boolean loading;
    private boolean preparing;
    private final javafx.animation.PauseTransition idleClose=new javafx.animation.PauseTransition(javafx.util.Duration.seconds(1));
    private final javafx.animation.PauseTransition startup = new javafx.animation.PauseTransition(javafx.util.Duration.millis(120));
    private final javafx.animation.PauseTransition ready = new javafx.animation.PauseTransition(javafx.util.Duration.millis(120));
    private final Button reload = CiUi.button("Reload editor");
    private long loadTime;
    private int retries;
    private List<ProjectImageEntry<BufferedImage>> images = List.of();
    private String selection;
    private WebView graph = new WebView();
    private Runnable rebuildCanvas;
    private final javafx.animation.Timeline watchdog=new javafx.animation.Timeline(
            new javafx.animation.KeyFrame(javafx.util.Duration.seconds(3),e->checkHeartbeat()));
    private long recoveredAt;
    private long activatedAt;
    private final Label status = new Label();
    private final ProgressBar overall = new ProgressBar(0);
    private final Button run = CiUi.button("Run workflow");
    private final Button stop = CiUi.button("Stop");
    private final Button results = CiUi.button("Open results");
    private final MenuButton recent = new MenuButton("Recent");
    private final Button arrange = CiUi.button("Auto Arrange");
    private Workflow workflow = Workflow.example();
    private final Map<String,String> metadataLabels = new HashMap<>();
    private final Map<String,Thread> metadataChecks = new HashMap<>();
    private final Map<String,String> metadataKeys = new HashMap<>();
    private WorkflowRun active;
    private final Button rerunAnalysis = CiUi.button("Run analysis only");
    private GraphEndpoint endpoint;
    private boolean dirty;
    private final Deque<Workflow> undo=new ArrayDeque<>(), redo=new ArrayDeque<>();
    private Workflow baseline;
    private WorkflowTrial trial;
    private Thread auditor;
    private JsonObject audit;
    private JsonObject historicalMetrics;
    private boolean trialPanel;
    private boolean trialStale;
    private long editorVersion;
    private StepSelection clipboard;
    private long pasteVersion;
    private List<String> pastedSteps=List.of();
    private final Button back=CiUi.button("Undo"), forward=CiUi.button("Redo");
    private final javafx.collections.ListChangeListener<javafx.stage.Window> stepIcons = change -> {
        while (change.next()) {
            for(var window:change.getRemoved())settingsWindows.remove(window);
            for (var window : change.getAddedSubList()) {
                if (!(window instanceof Stage child) || child.getOwner()!=stage) continue;
                if (configuring!=null) {
                    var id=configuring;
                    settingsWindows.put(child,id);
                    Platform.runLater(() -> {
                        if (!id.equals(settingsWindows.get(child))) return;
                        workflow.steps().stream().filter(s -> s.id().equals(id)).findFirst().ifPresent(s -> {
                            var menu = extensionMenu(s.kind().extensionMenu());
                            if (menu!=null && menu.getGraphic() instanceof javafx.scene.image.ImageView icon
                                    && icon.getImage()!=null && (child.getIcons().isEmpty() || child.getIcons().equals(stage.getIcons()))) {
                                child.getIcons().setAll(icon.getImage());
                            }
                            if (child.getIcons().isEmpty()) WorkflowIcon.apply(child);
                            CiUi.styleSettings(child,s.kind());
                        });
                    });
                } else if (child.getIcons().isEmpty()) WorkflowIcon.apply(child);
            }
        }
    };
    private AutoCloseable mcpRegistration;

    private Menu extensionMenu(String menu) {
        return menu == null ? null : gui.getMenu("Extensions>" + menu, false);
    }


    WorkflowWindow(QuPathGUI gui) {
        this.gui = gui;
        initializeStage(stage);
        name.setAccessibleText("Workflow name");
        name.setWrapText(false);
        name.setMaxWidth(Double.MAX_VALUE);
        name.getStyleClass().add("workflow-name");
        name.setId("workflow-name");
        recent.setId("workflow-recent");
        recent.setOnShowing(event -> guard(this::refreshRecent));
        var newButton = button("New", () -> { if (!isRunning() && discard()) resetEditor(Workflow.example(), null); });
        var load = button("Open…", this::chooseFile);
        load.setId("workflow-open");
        var save = button("Save", () -> save(false));
        var saveAs = button("Save As…", () -> save(true));
        var portable = button("Bilayers…", () -> {
            if (isRunning()) throw new IllegalStateException("Finish or stop the run before exporting.");
            new BilayersDialog(stage,project().getPath(),workflow,name.getText());
        });
        portable.setId("workflow-export-bilayers");
        save.setId("workflow-save");
        saveAs.setId("workflow-save-as");
        arrange.setId("workflow-auto-arrange");
        arrange.setOnAction(event -> guard(() -> {
            if (isRunning() || endpoint == null || viewedRun != null) return;
            AutoArrangeDialog.show(stage).ifPresent(options -> graph.getEngine().executeScript(
                    "window.dispatchEvent(new CustomEvent('workflow-arrange',{detail:" + Workflow.JSON.toJson(options) + "}))"));
        }));
        var mcp = button("Local MCP…", () -> mcp("show", new Class<?>[]{QuPathGUI.class}, gui));
        var help = button("AI Help", () -> WorkflowHelp.show(gui, stage));
        run.setId("workflow-run");
        run.setOnAction(event -> guard(() -> start(workflow, savedName == null ? name.getText() : savedName, selectedImages())));
        rerunAnalysis.setId("workflow-rerun-analysis");
        rerunAnalysis.setTooltip(new Tooltip("Run CI Analysis, Interactive, Plate or Track Analysis and Save Results using saved inputs."));
        rerunAnalysis.setOnAction(event -> guard(this::rerunAnalysis));
        stop.setOnAction(event -> { if(testing())trial.cancel(); else if (active != null) active.cancel(); });
        results.setOnAction(event -> guard(() -> {
            if(viewedRun!=null){QuPathGUI.openInBrowser(viewedRun.toUri().toString());return;}
            var report = active.snapshot();
            if (report.has("output")) QuPathGUI.openInBrowser(java.nio.file.Path.of(report.get("output").getAsString()).toUri().toString());
        }));
        stop.setDisable(true);
        results.setDisable(true);
        var heading = new Label("CI Workflow");
        heading.getStyleClass().add("workflow-title");
        // Do not resize the canvas as long filenames and phase messages arrive.
        status.setWrapText(false);
        status.setMinWidth(0);
        status.setMaxWidth(Double.MAX_VALUE);
        status.setId("workflow-status");
        overall.setMaxWidth(Double.MAX_VALUE);
        overall.setId("workflow-progress");
        var spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        name.setMinWidth(0);
        name.setTextOverrun(OverrunStyle.CENTER_ELLIPSIS);
        var fullName=new Tooltip();
        fullName.textProperty().bind(name.textProperty());
        name.setTooltip(fullName);
        HBox.setHgrow(name,Priority.ALWAYS);
        name.setStyle("-fx-text-fill: #41af98;");
        var glyph=new javafx.scene.shape.Polyline(0,5,5,0,10,5);
        glyph.setStyle("-fx-stroke: -fx-text-base-color; -fx-stroke-width: 1.7; -fx-fill: transparent;");
        collapse.setId("workflow-collapse");
        collapse.setGraphic(glyph);
        collapse.setMinWidth(34);
        collapse.setTooltip(new Tooltip("Collapse workflow window"));
        collapse.setAccessibleText("Collapse workflow window");
        var identity = new HBox(9, WorkflowIcon.view(28), heading, name, CiGuide.help(), help, mcp,collapse);
        identity.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        back.setId("workflow-undo");
        forward.setId("workflow-redo");
        back.setOnAction(e -> history(undo,redo));
        forward.setOnAction(e -> history(redo,undo));
        runs.setId("workflow-runs");
        runs.setOnShowing(e->guard(this::refreshRuns));
        CiUi.decorate(runs);
        currentFlow.setId("workflow-current");
        deleteRun.setId("workflow-delete-run");
        for(var b:List.of(deleteRun,currentFlow))b.managedProperty().bind(b.visibleProperty());
        deleteRun.setStyle("-fx-text-fill: #db776d;");
        var controls = new FlowPane(6,4,newButton,load,recent,save,saveAs,portable,
                new Separator(javafx.geometry.Orientation.VERTICAL),arrange,back,forward,
                new Separator(javafx.geometry.Orientation.VERTICAL),runs,currentFlow,deleteRun);
        controls.setPrefWrapLength(450);
        controls.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        var header = new VBox(8, identity, controls);
        header.getStyleClass().add("workflow-header");
        // Keep recovery available even when a failed WebView disables graph actions.
        var actions = new HBox(6, results, stop, rerunAnalysis, run);
        actions.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
        run.getStyleClass().add("workflow-run");
        reload.setVisible(false);
        reload.managedProperty().bind(reload.visibleProperty());
        reload.setId("workflow-reload");
        reload.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        reload.setTooltip(new Tooltip("Reload the editor without restarting the run (F5)"));
        reload.setOnAction(e -> guard(()->{retries=0;loadCanvas(true);}));
        reload.setAccessibleText("Reload editor");
        var buttons = new HBox(6, spacer, reload, actions);
        buttons.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
        var footer = new VBox(7, overall, status, buttons);
        footer.getStyleClass().add("workflow-footer");
        var root = new BorderPane(graph, header, null, footer, null);
        var layers = new StackPane(root);
        var scene = new Scene(layers, 1210, 690);
        scene.getStylesheets().add(WorkflowWindow.class.getResource("workspace.css").toExternalForm());
        CiUi.decorate(recent);
        reload.contentDisplayProperty().bind(javafx.beans.binding.Bindings.when(scene.widthProperty().lessThan(1120))
                .then(ContentDisplay.GRAPHIC_ONLY).otherwise(ContentDisplay.LEFT));
        for (var b : List.of(newButton, load, recent, save, saveAs, portable, arrange, back, forward, runs, currentFlow, deleteRun, results, stop, rerunAnalysis, help, mcp)) {
            b.setTooltip(new Tooltip(b.getText()));
            b.setAccessibleText(b.getText());
            b.contentDisplayProperty().bind(javafx.beans.binding.Bindings.when(scene.widthProperty().lessThan(1120))
                    .then(ContentDisplay.GRAPHIC_ONLY).otherwise(ContentDisplay.LEFT));
        }
        portable.setTooltip(new Tooltip("Export for Bilayers / BIOMERO…"));
        portable.setAccessibleText("Export for Bilayers / BIOMERO");
        header.spacingProperty().bind(javafx.beans.binding.Bindings.when(scene.heightProperty().lessThan(540)).then(2).otherwise(9));
        footer.spacingProperty().bind(header.spacingProperty());
        status.setTextOverrun(OverrunStyle.ELLIPSIS);
        var details = new Tooltip();
        details.textProperty().bind(status.textProperty());
        details.setWrapText(true);
        details.setMaxWidth(620);
        status.setTooltip(details);
        scene.getAccelerators().put(javafx.scene.input.KeyCombination.keyCombination("Shortcut+Z"),back::fire);
        scene.getAccelerators().put(javafx.scene.input.KeyCombination.keyCombination("Shortcut+Shift+Z"),forward::fire);
        scene.getAccelerators().put(javafx.scene.input.KeyCombination.keyCombination("Shortcut+Y"),forward::fire);
        scene.getAccelerators().put(javafx.scene.input.KeyCombination.keyCombination("F5"),()->{
            if(!preparing && reload.isVisible())reload.fire();
        });
        stage.setScene(scene);
        WorkflowWindowSize.remember(stage, gui.getStage());
        collapse.selectedProperty().addListener((obs,old,compact)->{
            var label=compact?"Expand workflow window":"Collapse workflow window";
            collapse.getTooltip().setText(label);
            collapse.setAccessibleText(label);
            glyph.setRotate(compact?180:0);
            if(compact){
                expandedHeight=stage.getHeight();
                expandedMaximized=stage.isMaximized();
                stage.getProperties().put("ciCompact",true);
                double chrome=Math.max(0,stage.getHeight()-scene.getHeight());
                if(expandedMaximized)stage.setMaximized(false);
                graph.setVisible(false);
                graph.setManaged(false);
                controls.setVisible(false);
                controls.setManaged(false);
                footer.setVisible(false);
                footer.setManaged(false);
                stage.setMinHeight(0);
                root.applyCss();
                double height=Math.ceil(chrome+header.prefHeight(scene.getWidth()));
                stage.setHeight(height);
                stage.setMaxHeight(height);
            }else{
                stage.setMaxHeight(Double.MAX_VALUE);
                stage.setMinHeight(390);
                graph.setVisible(true);
                graph.setManaged(true);
                controls.setManaged(true);
                controls.setVisible(true);
                footer.setManaged(true);
                footer.setVisible(true);
                stage.setHeight(expandedHeight);
                if(expandedMaximized)stage.setMaximized(true);
                stage.getProperties().remove("ciCompact");
                render();
            }
        });
        // Intercept the recovery chord before the embedded web view can consume it.
        var recoverKey=javafx.scene.input.KeyCombination.keyCombination("Shortcut+Shift+F5");
        scene.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED,event->{
            if (recoverKey.match(event)) {
                event.consume();
                Platform.runLater(this::recoverWindow);
            }
        });
        CiUi.decorate(root);
        stage.setOnCloseRequest(event -> {
            if (isRunning() || dirty) event.consume();
            if (isRunning() || !dirty || layers.getChildren().size() > 1) return;
            collapse.setSelected(false);
            // Do not open a nested native modal event loop during a WebView repaint.
            var closeTitle = new Label("Unsaved workflow", WorkflowIcon.view(28));
            closeTitle.setGraphicTextGap(10);
            closeTitle.getStyleClass().add("workflow-name");
            var yes = CiUi.button("Save");
            yes.setId("workflow-confirm-save");
            yes.getStyleClass().add("workflow-run");
            var no = CiUi.button("Discard");
            var cancel = CiUi.button("Cancel");
            cancel.setCancelButton(true);
            var choices = new HBox(10, cancel, no, yes);
            choices.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
            var question = new VBox(16, closeTitle, new Label("Save changes to the current workflow?"), choices);
            question.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
            question.setStyle("-fx-padding:20; -fx-background-color:-fx-base; -fx-background-radius:10; -fx-border-color:#238879; -fx-border-radius:10;");
            var shade = new StackPane(question);
            shade.setId("workflow-close-prompt");
            shade.setStyle("-fx-background-color:rgba(0,0,0,0.48);");
            var project = gui.getProject();
            Runnable dismiss = () -> {
                layers.getChildren().remove(shade);
                root.setDisable(false);
                graph.requestFocus();
            };
            cancel.setOnAction(e -> dismiss.run());
            no.setOnAction(e -> { dismiss.run(); if (project == gui.getProject()) stage.hide(); });
            yes.setOnAction(e -> {
                dismiss.run();
                if (project != gui.getProject()) return;
                guard(() -> save(false));
                if (!dirty) stage.hide();
            });
            root.setDisable(true);
            layers.getChildren().add(shade);
            cancel.requestFocus();
        });
        stage.setOnShowing(event -> javafx.stage.Window.getWindows().addListener(stepIcons));
        startup.setOnFinished(e -> prepare(opening));
        ready.setOnFinished(e -> checkCanvas());
        controls.disableProperty().bind(graph.disableProperty());
        actions.disableProperty().bind(graph.disableProperty());
        rebuildCanvas=()->{
            var old=graph;
            graph=new WebView();
            initializeCanvas(graph);
            graph.setManaged(old.isManaged());
            graph.setVisible(old.isVisible());
            graph.setDisable(true);
            graph.setOpacity(.02);
            controls.disableProperty().bind(graph.disableProperty());
            actions.disableProperty().bind(graph.disableProperty());
            root.setCenter(graph);
            old.getEngine().setOnError(null);
            old.getEngine().load(null);
        };
        watchdog.setCycleCount(javafx.animation.Animation.INDEFINITE);

        idleClose.setOnFinished(event -> {
            if(!stage.isShowing() && endpoint!=null){
                guard(endpoint::close);
                endpoint=null;
                graph.getEngine().load(null);
            }
        });
        stage.setOnHidden(event -> {
            resetReview();
            layers.getChildren().remove(1, layers.getChildren().size());
            root.setDisable(false);
            opening++;
            startup.stop();
            ready.stop();
            watchdog.stop();
            loading=false;
            resetMetadata();
            javafx.stage.Window.getWindows().removeListener(stepIcons);
            closeStepWindows();
            settingsWindows.clear();
            unregister();
            idleClose.playFromStart();
        });
        gui.projectProperty().addListener((obs, previous, current) -> {
            layers.getChildren().remove(1, layers.getChildren().size());
            root.setDisable(false);
            if (active != null) {active.cancel();active.series.close();}
            active = null;
            if (stage.isShowing()) beginOpen();
            refreshImages();
            replace(Workflow.example(), null);
            updateProgress();
        });
        initializeCanvas(graph);
        qupath.lib.gui.prefs.QuPathStyleManager.selectedStyleProperty().addListener((obs, before, after) -> render());
        refreshImages();
        replace(workflow, null);
    }

    private void initializeStage(Stage target) {
        target.initOwner(gui.getStage());
        target.setTitle("CI Workflow");
        WorkflowIcon.apply(target);
        target.setMinWidth(510);
        target.setMinHeight(390);
        target.outputScaleXProperty().addListener((o,b,scale)->{
            if(target==stage && target.isShowing())render();
        });
        target.addEventHandler(javafx.stage.WindowEvent.WINDOW_HIDDEN,e->collapse.setSelected(false));
        target.focusedProperty().addListener((o,b,focused)->{if(focused)activatedAt=System.nanoTime();});
    }

    /** Replace the native window and WebView, keeping the controller, undo stack, and run. */
    void recoverWindow() {
        guard(()->{
            if (!stage.isShowing()) { show(); return; }
            if (configuring!=null || !settingsWindows.isEmpty() || stage.getScene().getRoot().isDisabled())
                throw new IllegalStateException("Finish editing settings before recovering the window.");
            collapse.setSelected(false);
            var prior=stage;
            var scene=prior.getScene();
            var fresh=new Stage();
            initializeStage(fresh);
            WorkflowWindowSize.remember(fresh,gui.getStage());
            fresh.setX(prior.getX());
            fresh.setY(prior.getY());
            fresh.setWidth(prior.getWidth());
            fresh.setHeight(prior.getHeight());
            fresh.setMaximized(prior.isMaximized());
            fresh.setOnCloseRequest(prior.getOnCloseRequest());
            fresh.setOnHidden(prior.getOnHidden());
            fresh.setOnShowing(prior.getOnShowing());
            // Bypass normal close cleanup. The replacement owns the same active run and MCP registration.
            prior.setOnHidden(null);
            javafx.stage.Window.getWindows().removeListener(stepIcons);
            watchdog.stop();
            ready.stop();
            startup.stop();
            idleClose.stop();
            prior.hide();
            prior.setScene(null);
            stage=fresh;
            stage.setScene(scene);
            stage.show();
            retries=0;
            if (endpoint==null || preparing) beginOpen();
            else loadCanvas(true);
            stage.toFront();
        });
    }

    private void initializeCanvas(WebView view) {
        view.setStyle("-fx-background-color: transparent;");
        view.setPageFill(javafx.scene.paint.Color.TRANSPARENT);
        view.setContextMenuEnabled(false);
        view.setId("workflow-graph");
        var engine=view.getEngine();
        engine.setJavaScriptEnabled(true);
        engine.locationProperty().addListener((obs,before,after)->{
            if(view==graph && endpoint!=null && after!=null && !after.isEmpty() && !after.equals(endpoint.page()))
                engine.getLoadWorker().cancel();
        });
        engine.setOnError(event->Platform.runLater(()->{
            if(view==graph)recoverCanvas("Web view error");
        }));
        engine.getLoadWorker().stateProperty().addListener((o,b,after)->{
            if(after==javafx.concurrent.Worker.State.FAILED)
                Platform.runLater(()->{if(view==graph)recoverCanvas("Editor page failed");});
        });
    }

    private void checkHeartbeat(){
        if(!stage.isFocused() || stage.isIconified() || !graph.isVisible() || endpoint==null ||
                System.nanoTime()-activatedAt<10_000_000_000L)return;
        if(endpoint.silentSeconds()>=12)recoverCanvas("No response from the editor");
    }

    private void recoverCanvas(String reason){
        if(!stage.isShowing() || loading || preparing || !graph.isVisible())return;
        if(recoveredAt!=0 && System.nanoTime()-recoveredAt<60_000_000_000L){
            status.setText(reason+". Press F5 or choose Reload editor.");
            return;
        }
        recoveredAt=System.nanoTime();
        status.setText(reason+". Reloading the editor…");
        org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).warn("Reloading workflow editor: {}",reason);
        guard(()->{retries=0;loadCanvas(true);});
    }

    void show() {
        if (stage.isShowing()) {stage.toFront();return;}
        if (opening>0) rebuildCanvas.run();
        beginOpen();
        stage.show();
    }

    private void beginOpen() {
        idleClose.stop();
        preparing=true;
        opening++;
        loading=true;
        retries=0;
        ready.stop();
        graph.setDisable(true);
        graph.setOpacity(0.02);
        reload.setVisible(false);
        status.setText("Opening workflow…");
        startup.playFromStart();
    }

    // Project selection and extension loading can be in flight in the same JavaFX pulse.
    // Read workflow files and bind the local graph server outside that pulse.
    private void prepare(int generation) {
        if (!stage.isShowing()) return;
        var current = gui.getProject();
        var path = current==null ? null : current.getPath();
        var existing=endpoint;
        Thread.ofVirtual().name("ci-workflow-open").start(()->{
            Workflow next=null;
            String name=null;
            String problem=null;
            GraphEndpoint created=null;
            try {
                if(existing==null)try(var stream=WorkflowWindow.class.getResourceAsStream("graph/index.html")){
                    if(stream==null)throw new IOException("Missing graph/index.html");
                    created=new GraphEndpoint(stream.readAllBytes(), message ->
                            Platform.runLater(()->{if(!loading && stage.isShowing())guard(()->fromCanvas(message));}));
                }
                if(path!=null){
                    var recent=WorkflowRecent.read(path);
                    if(!recent.isEmpty()){
                        name=recent.getFirst();
                        var file=Workflow.file(path,name);
                        if(Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS))next=Workflow.read(file);
                    }
                }
            }catch(Exception|LinkageError ex){problem=detail(ex);}
            var reader=created;
            var saved=next;
            var file=name;
            var warning=problem;
            Platform.runLater(()->{
                if(generation!=opening||current!=gui.getProject()||!stage.isShowing()){
                    if(reader!=null)guard(reader::close);
                    return;
                }
                if(reader!=null)endpoint=reader;
                if(endpoint==null){
                    status.setText("Could not start the editor. "+warning);
                    reload.setVisible(true);
                    return;
                }
                try{
                    if(saved!=null){
                        if(dirty||!file.equals(savedName)||active==null||!saved.equals(workflow)){
                            restoreImages(saved);
                            resetEditor(saved,file);
                        }
                    }else if(dirty||savedName!=null)resetEditor(Workflow.example(),null);
                    loadCanvas(false);
                    if(warning!=null)status.setText("Could not reopen the workflow. "+warning);
                }catch(Exception|LinkageError ex){
                    status.setText(detail(ex));reload.setVisible(true);
                }
            });
        });
    }

    private void loadCanvas(boolean force){
        if(endpoint==null){beginOpen();return;}
        watchdog.stop();
        loading=true;
        if(force){
            opening++;
            rebuildCanvas.run();
        }
        graph.setDisable(true);
        reload.setVisible(false);
        loadTime=System.nanoTime();
        preparing=false;
        endpoint.resetRendered(opening);
        render();
        var engine=graph.getEngine();
        if(force || !endpoint.page().equals(engine.getLocation()) ||
                engine.getLoadWorker().getState()!=javafx.concurrent.Worker.State.SUCCEEDED)
            engine.load(endpoint.page());
        ready.playFromStart();
    }

    private void checkCanvas(){
        if(endpoint==null||!stage.isShowing())return;
        if(endpoint.rendered()>0){
            loading=false;
            // Publish MCP tools before the reopened canvas becomes interactive.
            if (mcpRegistration == null) guard(this::register);
            graph.setOpacity(1);
            graph.setDisable(false);
            reload.setVisible(true);
            watchdog.playFromStart();
            if(status.getText().startsWith("Opening workflow") || status.getText().contains("Reloading the editor") ||
                    status.getText().startsWith("The editor did not respond"))status.setText("");
            updateProgress();
        }else if(System.nanoTime()-loadTime>12_000_000_000L){
            if(retries++==0){loadCanvas(true);return;}
            status.setText("The editor did not respond. Reload to try again.");
            reload.setVisible(true);
        }else ready.playFromStart();
    }

    private void closeStepWindows() {
        for (var window : List.copyOf(javafx.stage.Window.getWindows())) {
            if (window instanceof Stage child && child.getOwner() == stage && child.isShowing()) child.hide();
        }
    }

    private void resetEditor(Workflow next, String filename) {
        closeStepWindows();
        if(active!=null)active.series.close();
        active = null;
        replace(next, filename);
        updateProgress();
    }

    private void replace(Workflow next, String filename) {
        replace(next,filename,null);
    }

    private void replace(Workflow next, String filename,Path snapshot) {
        viewedRun=snapshot;
        historicalMetrics=null;
        resetReview();
        editorVersion++;
        resetMetadata();
        undo.clear(); redo.clear(); baseline=next;
        workflow = next;
        setSavedName(filename);
        previousAnalysis.clear();
        savedMeasurements=null;
        if(restored!=null)restored.close();
        restored=null;
        if(filename!=null && gui.getProject()!=null && active==null) restoreArchives(next,filename);
        dirty = false;
        refreshSteps(null);
    }

    private PreviewSeries series(){return active==null?restored:active.series;}

    private void restoreArchives(Workflow next,String filename){
        var project=gui.getProject();
        var path=project.getPath();
        var snapshot=viewedRun;
        var previews=new PreviewSeries(next,this::render);
        restored=previews;
        Thread.ofVirtual().name("ci-workflow-archives").start(()->{
            var metrics=snapshot==null?RunStats.latest(path,filename,next):RunStats.load(snapshot);
            var replay=snapshot==null && next.has(Workflow.Kind.ANALYSIS)
                    ? ScriptMeasurements.latest(path,filename) : null;
            var results=new HashMap<String,java.nio.file.Path>();
            var thumbs=new HashMap<String,Path>();
            var savedOutputs=new HashMap<String,Path>();
            var refs=new HashMap<String,WorkflowRunDirectory.ListRef[]>();
            try{
                if(snapshot==null){
                    refs.putAll(WorkflowRunDirectory.latestPreviews(path,filename));
                    WorkflowRunDirectory.restoreSpotEntries(path,filename,next,refs);
                }
            }
            catch(IOException|RuntimeException ex){org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot restore image references",ex);}
            var catalog=new HashMap<String,ProjectImageEntry<BufferedImage>>();
            if(!refs.isEmpty() && next.separateFields()){
                try {
                    var fields=WorkflowRunDirectory.fieldProject(path,filename,false);
                    if(fields!=null)for(var e:fields.getImageList())catalog.put(e.getID(),e);
                }catch(IOException|RuntimeException ex){
                    org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).warn("Cannot reopen workflow fields",ex);
                }
            }
            for(var step:next.steps()) {
                if (step.kind()==Workflow.Kind.SAVE_RESULTS || step.kind()==Workflow.Kind.EXPORT) {
                    try {
                        var manifest=WorkflowRunDirectory.savedOutput(path,filename,snapshot,step);
                        if (manifest!=null) savedOutputs.put(step.id(),manifest);
                    } catch (IOException ex) {
                        org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot restore saved output",ex);
                    }
                }
                if(step.kind().producesProjectImages() && !step.keepOutputInProject() || step.kind()==Workflow.Kind.CONFLUENCE){
                    try{
                        var thumb=WorkflowRunDirectory.quality(path,filename,snapshot,step.id(),
                                step.kind()==Workflow.Kind.CONFLUENCE?"confluence.zip":"preview.jpg");
                        if(thumb!=null)thumbs.put(step.id(),thumb);
                    }catch(IOException ex){org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot restore step preview",ex);}
                }
                if(step.kind()==Workflow.Kind.HCS_PLATE_QUALITY || step.kind()==Workflow.Kind.CONFLUENCE){
                    try{
                        var report=WorkflowRunDirectory.quality(path,filename,snapshot,step.id(),
                                step.kind()==Workflow.Kind.CONFLUENCE?"confluence.html":"plate-quality.html");
                        if(report!=null)results.put(step.id(),report);
                    }catch(IOException ex){org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot restore quality report",ex);}
                }
                if(!step.kind().analysisArchive() && step.kind()!=Workflow.Kind.TRACKASTRA)continue;
                try {
                    var archive=snapshot==null ? WorkflowRunDirectory.latestAnalysisArchive(path,filename,step.id())
                            : WorkflowRunDirectory.archive(snapshot,step.id());
                    if(archive!=null)results.put(step.id(),archive);
                } catch(IOException ex){org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot read archive",ex);}
            }
            Platform.runLater(()->{
                if(project!=gui.getProject()||restored!=previews||active!=null)return;
                historicalMetrics=next.equals(workflow)?metrics:null;
                savedMeasurements=replay;
                previousAnalysis.putAll(results);
                if(!refs.isEmpty() && !next.separateFields())for(var entry:project.getImageList())catalog.put(entry.getID(),entry);
                for(var step:next.steps()){
                    var archive=results.get(step.id());
                    if(archive!=null && (step.kind().analysisArchive()||step.kind()==Workflow.Kind.TRACKASTRA))previews.set(step,List.of(),archive,false);
                    else if(thumbs.containsKey(step.id()))previews.set(step,List.of(),thumbs.get(step.id()),false);
                    else if(snapshot==null && step.kind()==Workflow.Kind.INPUT)previews.set(step,images,null,false);
                    else if(refs.containsKey(step.id()) || savedOutputs.containsKey(step.id())){
                        var entries=new ArrayList<ProjectImageEntry<BufferedImage>>();
                        for(var ref:refs.getOrDefault(step.id(),new WorkflowRunDirectory.ListRef[0])){
                            var e=catalog.get(ref.id());
                            if(e!=null && e.getImageName().equals(ref.name()))entries.add(e);
                        }
                        if(!entries.isEmpty())previews.set(step,entries,null,false);
                        else if(savedOutputs.containsKey(step.id()))previews.set(step,List.of(),savedOutputs.get(step.id()),false);
                    }
                }
                render();
            });
        });
    }

    private void setSavedName(String filename) {
        savedName = filename;
        runs.setDisable(filename==null || isRunning());
        currentFlow.setVisible(viewedRun!=null);
        deleteRun.setVisible(viewedRun!=null);
        name.setText(filename == null ? "Untitled" : filename.replaceFirst("\\.json$", ""));
    }

    private void refreshRuns() throws IOException {
        if(savedName==null || isRunning())return;
        var project=project();
        var filename=savedName;
        var folders=WorkflowRunDirectory.history(project.getPath(),filename);
        var history=new RunHistory(folders,viewedRun);
        history.populate(runs,stage,filename,path->guard(()->{
            if(project!=gui.getProject() || isRunning() || !discard() || project!=gui.getProject())return;
            WorkflowRunDirectory.requireRun(project.getPath(),filename,path);
            var snapshot=Workflow.read(path.resolve("workflow.json"));
            closeStepWindows();
            if(active!=null)active.series.close();
            active=null;
            restoreImages(snapshot);
            replace(snapshot,filename,path);
            name.setText(name.getText()+"  ·  "+path.getFileName().toString().replace('_',' '));
            updateProgress();
            status.setText("Saved run · Only archived results are shown. Use Save As to work with this version.");
        }),(paths,total)->guard(()->{
            if(project==gui.getProject() && filename.equals(savedName))deleteRuns(paths,total);
        }));
        if(!folders.isEmpty()){
            var animation=CiUi.item("Export animated workflow…",WorkflowIcon.view(16));
            animation.setId("workflow-export-animation");
            animation.setOnAction(event->Platform.runLater(()->guard(()->{
                if(stage.isShowing() && !isRunning() && project==gui.getProject())
                    new AnimationDialog(stage,project,filename,folders,viewedRun);
            })));
            runs.getItems().addFirst(animation);
        }
        if(viewedRun==null){
            var remove=CiUi.item("Delete workflow…");
            remove.setId("workflow-delete");
            remove.setOnAction(event->Platform.runLater(()->guard(()->{
                if(project==gui.getProject() && filename.equals(savedName) && viewedRun==null && stage.isShowing())
                    removeWorkflow(folders);
            })));
            runs.getItems().addAll(new SeparatorMenuItem(),remove);
        }
    }

    private void returnToCurrent() throws IOException {
        var file=savedName;
        if(!isRunning() && discard()){
            open(file);
            status.setText("Opened "+file);
        }
    }

    private static Map<ProjectImageEntry<BufferedImage>,Set<java.net.URI>> imageSources(Project<BufferedImage> project) throws IOException {
        var sources=new LinkedHashMap<ProjectImageEntry<BufferedImage>,Set<java.net.URI>>();
        for(var entry:project.getImageList())sources.put(entry,Set.copyOf(entry.getURIs()));
        return sources;
    }

    private boolean confirmRemoval(String filename,List<Path> folders,String total,Set<ProjectImageEntry<BufferedImage>> affected,Set<ProjectImageEntry<BufferedImage>> fields,boolean whole) {
        boolean many=folders.size()>1;
        var title=whole?"Delete workflow":many?"Delete runs":"Delete run";
        var confirm=new ButtonType(title+(affected.isEmpty()?"":" and images"),ButtonBar.ButtonData.OK_DONE);
        var ask=new Alert(Alert.AlertType.CONFIRMATION,"",ButtonType.CANCEL,confirm);
        ask.initOwner(stage);
        ask.setTitle(title);
        ask.setResizable(true);
        if(whole)CiUi.stepHeader(ask,"Delete workflow and all runs?");
        else ask.setHeaderText(filename+"  ·  "+(many?folders.size()+" runs":folders.getFirst().getFileName())
                    +(total==null||total.equals("Calculating…")?"":"  ·  "+total));
        var message=new Label(whole ? "Permanently delete "+filename+" from this project?\n\n"+
                (folders.isEmpty()?"This workflow has no saved runs.":"This removes "+folders.size()+
                (many?" runs":" run")+" ("+total+"), including saved results and all files in those run folders.")+
                "\n\nSource files outside the run folders stay in place. This cannot be undone."
                :many?"Permanently delete these workflow snapshots and all files in their run folders?"
                :"Permanently delete the workflow snapshot and all files in this run folder?\n"+folders.getFirst());
        message.setWrapText(true);
        message.setId("runs-confirm-message");
        message.setPrefWidth(480);
        message.setMinHeight(Region.USE_PREF_SIZE);
        var content=new VBox(10,message);
        content.setPrefWidth(490);
        content.setMinHeight(Region.USE_PREF_SIZE);
        if(many || whole && !folders.isEmpty()){
            var dates=new ListView<String>();
            dates.setId("runs-confirm-dates");
            dates.getItems().setAll(folders.stream().map(p->p.getFileName().toString()).toList());
            dates.setPrefHeight(Math.min(140,folders.size()*30+12));
            content.getChildren().add(dates);
        }
        if(!affected.isEmpty()){
            var warning=new Label((affected.size()==1?"One project image uses":affected.size()+" project images use")+
                    " files in these runs. Deleting the runs also removes the listed entries and their saved annotations, detections and measurements.");
            warning.setWrapText(true);
            warning.setId("runs-confirm-warning");
            warning.setPrefWidth(480);
            warning.setMinHeight(Region.USE_PREF_SIZE);
            warning.setStyle("-fx-font-weight: bold;");
            var list=new ListView<String>();
            list.setId("runs-confirm-images");
            list.getItems().setAll(affected.stream().map(e->(fields.contains(e)?"Field project · ":"")+e.getImageName()+"  ·  ID "+e.getID()).toList());
            list.setPrefHeight(Math.min(155,affected.size()*30+12));
            content.getChildren().addAll(warning,list);
        }
        ask.getDialogPane().setContent(content);
        ask.getDialogPane().setMinHeight(Region.USE_PREF_SIZE);
        ask.setOnShown(e->ask.getDialogPane().getScene().getWindow().sizeToScene());
        CiUi.decorate(ask.getDialogPane());
        var remove=(Button)ask.getDialogPane().lookupButton(confirm);
        if(whole){remove.setId("workflow-confirm-delete");remove.setStyle("-fx-background-color:#963b36; -fx-text-fill:white;");}
        remove.setDefaultButton(false);
        ((Button)ask.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return ask.showAndWait().orElse(ButtonType.CANCEL)==confirm;
    }

    private void deleteRun() throws Exception {
        if(viewedRun!=null)deleteRuns(List.of(viewedRun),null);
    }

    private void deleteRuns(List<Path> folders,String total) throws Exception {
        removeSaved(folders,total,false);
    }

    private void removeWorkflow(List<Path> folders) throws Exception {
        if(savedName==null || viewedRun!=null || isRunning() || graph.isDisabled())return;
        if(dirty){status.setText("Save or discard your workflow edits before deleting it.");return;}
        removeSaved(folders,null,true);
    }

    private void removeSaved(List<Path> folders,String total,boolean whole) throws Exception {
        var viewed=viewedRun;
        var project=project();
        var filename=savedName;
        var expected=baseline;
        if((!whole && folders.isEmpty()) || filename==null || isRunning() || graph.isDisabled())return;
        var selected=new LinkedHashSet<>(folders);
        if(selected.contains(viewed) && !discard())return;
        if(project!=gui.getProject() || viewedRun!=viewed || !filename.equals(savedName))return;
        var path=project.getPath();
        var sources=imageSources(project);
        graph.setDisable(true);
        status.setText("Checking project images…");
        Thread.ofVirtual().name("ci-delete-runs").start(()->{
            var deleted=new LinkedHashSet<Path>();
            var removed=new LinkedHashSet<ProjectImageEntry<BufferedImage>>();
            try{
                long bytes=0;
                if(whole){
                    WorkflowRunDirectory.checkRemoval(path,filename,expected,folders);
                    for(var folder:folders)bytes+=WorkflowRunDirectory.size(folder);
                }
                String size=whole?RunHistory.size(bytes):total;
                for(var folder:selected)WorkflowRunDirectory.requireRun(path,filename,folder);
                var current=selected.contains(viewed)?Workflow.read(path,filename):null;
                var byRun=new LinkedHashMap<Path,List<ProjectImageEntry<BufferedImage>>>();
                for(var folder:selected)byRun.put(folder,new ArrayList<>());
                var affected=new LinkedHashSet<ProjectImageEntry<BufferedImage>>();
                var checked=new HashMap<java.net.URI,Path>();
                var fieldProject=WorkflowRunDirectory.fieldProject(path,filename,false);
                var fieldSources=fieldProject==null?Map.<ProjectImageEntry<BufferedImage>,Set<java.net.URI>>of():imageSources(fieldProject);
                var allSources=new LinkedHashMap<>(sources);
                allSources.putAll(fieldSources);
                for(var source:allSources.entrySet())for(var uri:source.getValue()){
                    if(!checked.containsKey(uri))checked.put(uri,WorkflowRunDirectory.referencedRun(selected,uri));
                    var match=checked.get(uri);
                    if(match!=null){
                        affected.add(source.getKey());
                        byRun.get(match).add(source.getKey());
                        break;
                    }
                }
                // Check the whole selection before removing anything, then each folder just before deletion.
                boolean confirmed=WorkflowImageObjects.applyOnFx(()->{
                    if(project!=gui.getProject() || viewedRun!=viewed || !stage.isShowing() || isRunning())return false;
                    if(whole && (dirty || !filename.equals(savedName) || baseline!=expected))return false;
                    if(!confirmRemoval(filename,folders,size,affected,fieldSources.keySet(),whole))return false;
                    if(project!=gui.getProject() || viewedRun!=viewed || !stage.isShowing() || isRunning())return false;
                    if(whole && (dirty || !filename.equals(savedName) || baseline!=expected))return false;
                    for(var folder:selected)WorkflowRunDirectory.requireRun(path,filename,folder);
                    if(!sources.equals(imageSources(project)))
                        throw new IOException("The project or run changed. Review it before deleting.");
                    for(var viewer:gui.getViewerManager().getAllViewers()){
                        var data=viewer.getImageData();
                        if(data!=null && affected.contains(project.getEntry(data)) && data.isChanged())
                            throw new IOException("Save or close the modified image before deleting the run.");
                    }
                    closeStepWindows();
                    status.setText(whole?"Deleting workflow and runs…":"Deleting selected runs…");
                    return true;
                });
                if(confirmed && whole)WorkflowRunDirectory.checkRemoval(path,filename,expected,folders);
                if(confirmed)for(var folder:selected){
                    WorkflowRunDirectory.requireRun(path,filename,folder);
                    var entries=byRun.get(folder);
                    WorkflowImageObjects.applyOnFx(()->{
                        if(project!=gui.getProject() || viewedRun!=viewed || isRunning() || !stage.isShowing())
                            throw new IOException("Workflow or project changed.");
                        if(!entries.isEmpty()){
                            if(!sources.equals(imageSources(project)))throw new IOException("Project images changed.");
                            for(var viewer:List.copyOf(gui.getViewerManager().getAllViewers())){
                                var data=viewer.getImageData();
                                if(data!=null && entries.contains(project.getEntry(data))){
                                    if(data.isChanged())throw new IOException("Save or close the modified image first.");
                                    viewer.setImageData(null);
                                }
                            }
                            var local=entries.stream().filter(sources::containsKey).toList();
                            var hidden=entries.stream().filter(fieldSources::containsKey).toList();
                            if(!hidden.isEmpty()){
                                fieldProject.removeAllImages(hidden,true);
                                fieldProject.syncChanges();
                                removed.addAll(hidden);
                            }
                            if(!local.isEmpty()){
                                project.removeAllImages(local,true);
                                removed.addAll(local);
                                local.forEach(sources::remove);
                                project.syncChanges();
                                gui.refreshProject();
                            }
                        }
                        return null;
                    });
                    WorkflowRunDirectory.delete(path,filename,folder);
                    deleted.add(folder);
                }
                if(confirmed && whole)WorkflowRunDirectory.deleteDefinition(path,filename,expected);
                Platform.runLater(()->{
                    if(project!=gui.getProject()||viewedRun!=viewed)return;
                    graph.setDisable(false);
                    if(!confirmed){status.setText(whole?"Workflow kept.":"No runs deleted.");return;}
                    if(whole){
                        refreshImages();
                        resetEditor(Workflow.example(),null);
                        WorkflowRecent.forget(path,filename);
                        recent.getItems().clear();
                        runs.getItems().clear();
                        status.setText("Deleted "+filename+" and "+deleted.size()+(deleted.size()==1?" run.":" runs."));
                        return;
                    }
                    if(current!=null){
                        restoreImages(current);
                        resetEditor(current,filename);
                    }else refreshAfterRemoval(deleted,removed);
                    status.setText("Deleted "+deleted.size()+" run(s) · "+removed.size()+" project image(s) removed.");
                });
            }catch(Exception ex){
                Platform.runLater(()->{
                    if(project!=gui.getProject()||viewedRun!=viewed)return;
                    graph.setDisable(false);
                    if(!deleted.isEmpty() || !removed.isEmpty()){
                        if(deleted.contains(viewed))guard(()->open(filename));
                        else refreshAfterRemoval(deleted,removed);
                    }
                    status.setText("Deleted "+deleted.size()+" of "+selected.size()+" runs · "+removed.size()+" project image(s) removed. "+detail(ex));
                });
            }
        });
    }

    private void refreshAfterRemoval(Set<Path> deleted,Set<ProjectImageEntry<BufferedImage>> removed){
        // Keep unrelated edits, undo history and the currently viewed snapshot.
        images=images.stream().filter(e->!removed.contains(e)).toList();
        if(active!=null){
            var state=active.snapshot();
            if(!active.usesAny(deleted) && removed.isEmpty() && (!state.has("output") || !deleted.contains(Path.of(state.get("output").getAsString()))))return;
            active.series.close();
            active=null;
        }
        previousAnalysis.clear();
        savedMeasurements=null;
        if(restored!=null)restored.close();
        restoreArchives(workflow,savedName);
        updateProgress();
    }

    private void changed(Workflow next, String id) {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing the graph.");
        commitEdit(next.view(workflow.editor()),id);
    }

    private void commitEdit(Workflow next,String id) {
        if(isRunning() && (!next.steps().equals(workflow.steps()) || !next.links().equals(workflow.links())))
            throw new IllegalStateException("Wait for the run to finish.");
        if(workflow.equals(next)) return;
        undo.push(workflow);
        if(undo.size()>60) undo.removeLast();
        redo.clear();
        if(!next.links().equals(workflow.links()) || !next.steps().equals(workflow.steps()))cancelAudit();
        if(!next.links().equals(workflow.links())||!next.steps().equals(workflow.steps()))historicalMetrics=null;
        workflow=next;
        dirty=!workflow.equals(baseline);
        refreshSteps(id);
    }

    private void history(Deque<Workflow> from,Deque<Workflow> to) {
        if(from.isEmpty() || isRunning()) return;
        closeStepWindows();
        to.push(workflow);
        cancelAudit();
        workflow=from.pop();
        if (!Objects.equals(savedSelection(workflow),savedSelection(to.peek()))) restoreImages(workflow);
        if(series()!=null)for(var step:workflow.steps()) {
            var box=workflow.editor().boxes().get(step.id());
            series().toggle(step.id(),box!=null && box.preview());
        }
        dirty=!workflow.equals(baseline);
        refreshSteps(null);
    }

    private void subworkflow(JsonArray args) throws IOException {
        if(isRunning()) return;
        var op=args.get(1).getAsString();
        var view=workflow.editor();
        if("create".equals(op)) {
            var members=args.get(2).getAsJsonArray().asList().stream().map(JsonElement::getAsString).distinct().toList();
            if(members.size()<2 || members.stream().anyMatch(id -> workflow.step(id).kind().isSource()))
                throw new IllegalArgumentException("Select at least two steps, excluding image sources.");
            var dialog=new TextInputDialog("Subworkflow "+(view.groups().size()+1));
            dialog.initOwner(stage);
            dialog.setTitle("Group steps");
            CiUi.stepHeader(dialog,"Group "+members.size()+" steps");
            dialog.setContentText("Name");
            CiUi.decorate(dialog.getDialogPane());
            var title=dialog.showAndWait().orElse(null);
            if(title!=null) commitEdit(workflow.view(view.group(null,new CanvasLayout.Group(title,members,true))),null);
        } else if("insert".equals(op)) {
            record Part(Workflow source,CanvasLayout.Group group,String file){
                public String toString(){return group.title()+"  ·  "+file;}
            }
            var parts=new ArrayList<Part>();
            for(var g:view.groups()) parts.add(new Part(workflow,g,"Current graph"));
            for(var file:saved()) {
                if(file.equals(savedName)) continue;
                try {
                    var source=Workflow.read(project().getPath(),file);
                    for(var g:source.editor().groups()) parts.add(new Part(source,g,file));
                } catch (Exception ex) { org.slf4j.LoggerFactory.getLogger(WorkflowWindow.class).debug("Cannot read {}",file,ex); }
            }
            if(parts.isEmpty()) throw new IllegalArgumentException("Select processing steps with Ctrl-click or a rectangle, then choose Group.");
            var choose=new ChoiceDialog<>(parts.getFirst(),parts);
            choose.initOwner(stage); choose.setTitle("Insert subworkflow");
            CiUi.stepHeader(choose,"Insert an independent copy");
            choose.setContentText("Subworkflow");
            choose.getDialogPane().setExpandableContent(new Label("Review scripts and destinations before running."));
            CiUi.decorate(choose.getDialogPane());
            var part=choose.showAndWait().orElse(null);
            if(part!=null) commitEdit(CanvasLayout.insert(workflow,part.source(),part.group(),position(args.get(2)),
                    position(args.get(3)),args.size()>4 && args.get(4).getAsBoolean()),null);
        } else {
            var old=view.find(args.get(2).getAsString());
            commitEdit(workflow.view(view.group(old, "ungroup".equals(op) ? null :
                    new CanvasLayout.Group(old.title(),old.members(),!old.collapsed()))),null);
        }
    }

    private void refreshSteps(String id) {
        selection = id;
        render();
    }

    private void add(Workflow.Kind kind, double x, double y) {
        if (kind == Workflow.Kind.INPUT && workflow.has(kind))
            throw new IllegalArgumentException("There is already a Project images step.");
        if (!WorkflowRun.available(kind, gui)) throw new IllegalArgumentException(WorkflowRun.missingExtension(kind));
        var list = new ArrayList<>(workflow.steps());
        if (kind == Workflow.Kind.HCS_PLATE)
            list.removeIf(step -> step.kind() == Workflow.Kind.INPUT && step.settings().isEmpty()
                    && workflow.links().stream().noneMatch(link -> link.source().equals(step.id())));
        var id = kind.name().toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 6);
        list.add(Workflow.Step.create(id, kind, x, y));
        changed(new Workflow(1, list, workflow.links()), id);
    }

    private void connect(String from,String to,Workflow.Port port,Workflow.Link old) {
        if(isRunning())return;
        if (!workflow.step(from).outputs().contains(port) || !workflow.step(to).kind().inputs().contains(port))
            throw new IllegalArgumentException("Connect ports with the same data type.");
        if (workflow.step(to).kind() == Workflow.Kind.OMERO_RESULTS && workflow.step(from).kind() != Workflow.Kind.ANALYSIS)
            throw new IllegalArgumentException("Connect Results from CI Analysis to Send to OMERO.");
        var list = new ArrayList<>(workflow.links());
        var next=new Workflow.Link(from,to,port);
        var layout=workflow.editor();
        if(old==null)list.add(next);
        else {
            int index=list.indexOf(old);
            if(index<0 || old.port()!=port || !old.source().equals(from) && !old.target().equals(to))
                throw new IllegalArgumentException("Connection changed. Please try again.");
            list.set(index,next);
            var points=layout.routes().get(CanvasLayout.key(old));
            if(points!=null)layout=layout.route(CanvasLayout.key(next),points);
        }
        commitEdit(new Workflow(1,workflow.steps(),list,layout),to);
    }

    private static Set<String> selectedIds(JsonArray array) {
        var ids = new LinkedHashSet<String>();
        for (var id : array) ids.add(id.getAsString());
        return ids;
    }

    private void removeSteps(Set<String> ids) {
        if (isRunning() || viewedRun!=null) return;
        var before=workflow;
        var next=StepSelection.remove(before,ids);
        int count=before.links().size()-next.links().size();
        String title=ids.size()==1 ? "Remove workflow step" : "Remove workflow steps";
        String label=ids.size()==1 ? before.step(ids.iterator().next()).kind().label : ids.size()+" selected steps";
        var dialog = new Alert(Alert.AlertType.CONFIRMATION,
                "Remove "+label+" and "+count+(count==1?" connection":" connections")+"?",
                ButtonType.OK, ButtonType.CANCEL);
        dialog.setTitle(title);
        CiUi.stepHeader(dialog,title);
        dialog.initOwner(stage);
        CiUi.decorate(dialog.getDialogPane());
        if (dialog.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        if (workflow!=before || isRunning()) throw new IllegalStateException("Workflow changed. Select the steps again.");
        for (var child:List.copyOf(settingsWindows.keySet()))
            if(settingsWindows.get(child)!=null && ids.contains(settingsWindows.get(child)))child.hide();
        commitEdit(next,null);
    }

    private void pasteSelection(StepSelection source,JsonArray args) {
        if (source==null) throw new IllegalArgumentException("Copy some workflow steps first.");
        var paste=source.paste(workflow,position(args.get(2)),position(args.get(3)),args.get(4).getAsBoolean());
        pastedSteps=paste.ids();
        pasteVersion++;
        commitEdit(paste.graph(),pastedSteps.getFirst());
    }

    private void updateStep(String id, java.util.function.UnaryOperator<Workflow.Step> update) {
        changed(new Workflow(1, workflow.steps().stream().map(step -> step.id().equals(id) ? update.apply(step) : step)
                .toList(), workflow.links()), id);
    }

    private void resetMetadata() {
        metadataChecks.values().forEach(Thread::interrupt);
        metadataChecks.clear();
        metadataKeys.clear();
        metadataLabels.clear();
    }

    private boolean metadataPending(String id) {
        var seen = new HashSet<String>();
        while (seen.add(id)) {
            var current = id;
            var link = workflow.links().stream().filter(l -> l.target().equals(current)
                    && l.port()==Workflow.Port.IMAGES).findFirst().orElse(null);
            if (link == null) return true;
            var source = workflow.step(link.source());
            if (source.kind()==Workflow.Kind.INPUT) return images.isEmpty();
            if (!source.bypass() && (source.kind().producesProjectImages() || source.kind()==Workflow.Kind.HCS_PLATE
                    || source.kind()==Workflow.Kind.CALIBRATION || source.kind()==Workflow.Kind.GROOVY)) return true;
            id = source.id();
        }
        return true;
    }

    private String metadataStatus(Workflow.Step step) {
        String id = step.id();
        if (metadataPending(id)) {
            if (upstreamHcs(id)!=null) return "Preview HCS field";
            if (!images.isEmpty()) return "Source preview · " + images.size() + (images.size()==1 ? " image" : " images");
            return gui.getImageData()==null ? "Choose images" : "Preview open image";
        }
        var entries = List.copyOf(images);
        String key = step.settings().toString()+entries.stream().map(ProjectImageEntry::getID).toList();
        if (!key.equals(metadataKeys.put(id,key))) {
            var old = metadataChecks.remove(id);
            if (old!=null) old.interrupt();
            metadataLabels.put(id,"Checking metadata…");
            var settings = step.adapterSettings().deepCopy();
            var task = Thread.ofVirtual().unstarted(() -> {
                var self = Thread.currentThread();
                String result;
                try {
                    // Coalesce rapid graph changes before opening any Bio-Formats readers.
                    Thread.sleep(250);
                    result = (String) WorkflowRun.adapter(step.kind()).getMethod("previewMetadata",List.class,JsonObject.class)
                            .invoke(null, entries, settings);
                } catch (InterruptedException obsolete) { return;
                } catch (NoSuchMethodException legacy) { result = "Ready"; }
                catch (Exception problem) { result = "Check metadata"; }
                String label = result;
                Platform.runLater(() -> {
                    if (metadataChecks.remove(id, self)) {
                        metadataLabels.put(id,label);
                        if(stage.isShowing()) render();
                    }
                });
            });
            metadataChecks.put(id,task);
            task.start();
        }
        return metadataLabels.get(id);
    }

    private JsonObject configureDeconvolution(Workflow.Step step, qupath.lib.images.ImageData<BufferedImage> sample) throws Exception {
        try {
            boolean pending = metadataPending(step.id());
            var entries = upstreamHcs(step.id()) == null ? List.copyOf(images) : List.<ProjectImageEntry<BufferedImage>>of();
            var preview = sample != null ? sample : entries.isEmpty() ? gui.getImageData() : null;
            return (JsonObject) WorkflowRun.adapter(step.kind()).getMethod("configureInputs",QuPathGUI.class,
                    javafx.stage.Window.class,qupath.lib.images.ImageData.class,JsonObject.class,List.class,boolean.class)
                    .invoke(null,gui,stage,preview,step.adapterSettings().deepCopy(),entries,pending);
        } catch(NoSuchMethodException legacy) {
            return WorkflowRun.configure(gui,stage,step,gui.getImageData());
        } finally { metadataKeys.remove(step.id()); }
    }

    private void configure(String id) throws Exception {
        for (var item : settingsWindows.entrySet()) {
            if (id.equals(item.getValue()) && item.getKey().isShowing()) {
                item.getKey().toFront();
                item.getKey().requestFocus();
                return;
            }
        }
        var previous=configuring;
        configuring=id;
        try{configureStep(id);}
        finally{configuring=previous;}
    }

    private void configureStep(String id) throws Exception {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing settings.");
        var step = workflow.step(id);
        if (!WorkflowRun.available(step.kind(), gui)) throw new IllegalStateException(WorkflowRun.missingExtension(step.kind()));
        if (step.kind() == Workflow.Kind.INPUT) {
            if(viewedRun!=null)throw new IllegalStateException("Use Save As before changing the project image selection.");
            chooseImages(step); return;
        }
        var entry = images.isEmpty() ? null : images.getFirst();
        if(SpotFrames.supports(step) && series()!=null){
            var displayed=series().displayedEntry(id);
            if(displayed!=null)entry=displayed;
        }
        var previousInputs = active != null && step.kind().analysisSettings()
                ? active.interactiveInputs(workflow, id) : List.<ProjectImageEntry<BufferedImage>>of();
        if(active!=null && !active.sameSelection(images))previousInputs=List.of();
        if (step.kind() == Workflow.Kind.INTERACTIVE_ANALYSIS && previousInputs.isEmpty() && upstreamHcs(id) == null)
            previousInputs = List.copyOf(images);
        var project = project();
        qupath.lib.images.ImageData<BufferedImage> data = null;
        boolean resultTables = step.kind() == Workflow.Kind.ANALYSIS && workflow.links().stream()
                .anyMatch(link -> link.target().equals(id) && link.port() == Workflow.Port.RESULTS);
        if (step.kind() == Workflow.Kind.DECONVOLVE) {
            var plate = upstreamHcs(id);
            if (plate != null) data = WorkflowRun.hcsExample(plate);
        }
        if (previousInputs.isEmpty() && step.kind() != Workflow.Kind.DECONVOLVE && step.kind() != Workflow.Kind.SAVE_RESULTS && step.kind() != Workflow.Kind.OMERO_RESULTS
                && step.kind() != Workflow.Kind.GROOVY && step.kind() != Workflow.Kind.HCS_PLATE
                && step.kind() != Workflow.Kind.HCS_PLATE_QUALITY) {
            var hcs = upstreamHcs(step.id());
            if (hcs != null) data = WorkflowRun.hcsExample(hcs);
            else if (entry != null) data = entry.readImageData();
            else if (!resultTables && !step.kind().analysisSettings() && step.kind()!=Workflow.Kind.COMPARE_SEGMENTATIONS)
                throw new IllegalArgumentException("Choose a project image or connect an HCS Plate with selected wells.");
        }
        try (var server = data == null ? null : data.getServer()) {
            var configuredStep = step;
            if(step.kind()==Workflow.Kind.SPOT_TRACKING && step.settings().isEmpty()){
                var source=workflow.links().stream().filter(link->link.target().equals(id))
                        .map(link->workflow.step(link.source())).filter(s->s.kind()==Workflow.Kind.SPOT_DETECTION).findFirst();
                if(source.isPresent()){
                    var cfg=WorkflowSpots.settings(source.get().settings(),false);
                    var settings=new JsonObject();
                    for(var key:List.of("prefix","framePrefix","channel","frames","previewFrame"))settings.add(key,cfg.get(key));
                    configuredStep=new Workflow.Step(id,step.kind(),step.x(),step.y(),settings,step.bypass());
                }
            }
            if (step.kind()==Workflow.Kind.COMPARE_SEGMENTATIONS)
                configuredStep=new Workflow.Step(id,step.kind(),step.x(),step.y(),
                        WorkflowCompareSegmentations.withSources(workflow,id,step.settings().deepCopy()),step.bypass());
            if (step.kind()==Workflow.Kind.EXTRA_MEASUREMENTS){
                var input=step.settings().deepCopy();
                var upstream=workflow.upstreamIds(id);
                var parents=workflow.steps().stream().filter(n->upstream.contains(n.id()) && !n.bypass() && (n.kind()==Workflow.Kind.SEGMENTATION || n.kind()==Workflow.Kind.CHANNEL_THRESHOLD))
                        .map(Workflow.Step::id).toList();
                input.add("_segmentationSteps",Workflow.JSON.toJsonTree(parents));
                var labels=new JsonObject();
                for(var parent:parents){
                    var config=workflow.step(parent).settings();
                    var engine=config.get("engine");
                    if(engine!=null && engine.isJsonPrimitive())labels.addProperty(parent,engine.getAsString());
                    else if(workflow.step(parent).kind()==Workflow.Kind.CHANNEL_THRESHOLD)labels.addProperty(parent,"Single Channel Threshold");
                }
                input.add("_stepLabels",labels);
                configuredStep=new Workflow.Step(id,step.kind(),step.x(),step.y(),input,step.bypass());
            }
            if (resultTables) {
                var input = step.settings().deepCopy();
                input.addProperty("_resultInputs", true);
                configuredStep = new Workflow.Step(id, step.kind(), step.x(), step.y(), input, step.bypass());
            }
            var previewSeries=series();
            var previewEntry=entry;
            var settings = SpotFrames.supports(step) && previewSeries!=null && previewEntry!=null && upstreamHcs(id)==null
                    ? SpotDialog.show(stage,data,configuredStep.adapterSettings(),step.kind()==Workflow.Kind.SPOT_TRACKING,
                            movie->previewSeries.timeline(id,previewEntry.getID(),movie))
                    : step.kind().analysisSettings()
                    ? WorkflowRun.configureInteractive(gui, stage, step, data, previousInputs, interactiveArchive(project, id))
                    : step.kind() == Workflow.Kind.DECONVOLVE ? configureDeconvolution(step, data)
                    : WorkflowRun.configure(gui, stage, configuredStep, data);
            if (settings != null && stage.isShowing() && gui.getProject() == project) {
                // Modeless settings remain valid when the user moves or resizes the card.
                var current = workflow.steps().stream().filter(n -> n.id().equals(id)).findFirst().orElse(null);
                if (current == null || current.kind() != step.kind()) return;
                if (!current.adapterSettings().equals(step.adapterSettings()))
                    throw new IllegalStateException("Step settings changed. Reopen Settings to review the current values.");
                if (current.kind().offersRetention() && current.settings().has(Workflow.KEEP_OUTPUT))
                    settings.add(Workflow.KEEP_OUTPUT, current.settings().get(Workflow.KEEP_OUTPUT));
                boolean saveSettings = step.kind() == Workflow.Kind.INTERACTIVE_ANALYSIS && viewedRun==null && savedName != null && !dirty;
                updateStep(id, old -> new Workflow.Step(id, old.kind(), old.x(), old.y(), settings, old.bypass()));
                if (saveSettings) save(false);
            }
        }
    }

    private java.nio.file.Path interactiveArchive(Project<BufferedImage> project, String id) throws IOException {
        if(viewedRun!=null)return WorkflowRunDirectory.archive(viewedRun,id);
        var current = active == null ? null : active.resultsArchive(id);
        if (current != null || savedName == null) return current;
        return WorkflowRunDirectory.latestAnalysisArchive(project.getPath(), savedName, id);
    }

    private Workflow.Step upstreamHcs(String id) {
        var visited = new HashSet<String>();
        var pending = new ArrayDeque<String>();
        pending.add(id);
        while (!pending.isEmpty()) {
            var next = pending.removeFirst();
            if (!visited.add(next)) continue;
            var step = workflow.step(next);
            if (step.kind() == Workflow.Kind.HCS_PLATE && !step.adapterSettings().isEmpty()) return step;
            workflow.links().stream().filter(link -> link.target().equals(next)).map(Workflow.Link::source).forEach(pending::add);
        }
        return null;
    }

    private void save(boolean chooseName) throws IOException {
        if (isRunning()) throw new IllegalStateException("Finish or stop the run before saving the editor.");
        var current = project();
        var filename = savedName;
        if (chooseName || filename == null || viewedRun!=null) {
            var editor = new TextField(filename == null ? "" : viewedRun==null?name.getText():WorkflowRunDirectory.name(filename)+" copy");
            editor.setPrefColumnCount(32);
            var dialog = fileDialog(chooseName ? "Save workflow as" : "Save workflow", "Workflow name", editor, "Save");
            dialog.setOnShown(e -> { editor.requestFocus(); editor.selectAll(); });
            var entered = dialog.showAndWait();
            if (entered.isEmpty() || gui.getProject() != current) return;
            var target = Workflow.file(current.getPath(), entered.get().strip());
            filename = target.getFileName().toString();
            if (Files.exists(target)) {
                var replace = new ButtonType("Replace", ButtonBar.ButtonData.OK_DONE);
                var confirm = new Alert(Alert.AlertType.CONFIRMATION,
                        "A workflow named " + filename + " already exists. Replace it?", replace, ButtonType.CANCEL);
                confirm.initOwner(stage);
                confirm.setTitle("Replace workflow");
                CiUi.stepHeader(confirm, "Replace workflow");
                CiUi.decorate(confirm.getDialogPane());
                if (confirm.showAndWait().orElse(ButtonType.CANCEL) != replace || gui.getProject() != current) return;
            }
        }
        workflow.save(current.getPath(), filename);
        baseline=workflow;
        viewedRun=null;
        setSavedName(filename);
        updateProgress();
        dirty = false;
        WorkflowRecent.remember(current.getPath(), filename);
        status.setText("Saved " + filename);
    }

    private List<String> saved() throws IOException {
        try (var files = Files.list(Workflow.projectDirectory(project().getPath()))) {
            return files.filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .map(path -> path.getFileName().toString()).filter(value -> value.endsWith(".json")).sorted().toList();
        }
    }

    private void chooseFile() throws IOException {
        if (isRunning() || !discard()) return;
        var files = saved();
        if (files.isEmpty()) { status.setText("This project has no saved workflows."); return; }
        var choices = new ComboBox<String>();
        choices.getItems().setAll(files);
        choices.setVisibleRowCount(14);
        choices.setMaxWidth(Double.MAX_VALUE);
        choices.setValue(files.contains(savedName) ? savedName : files.getFirst());
        var current = gui.getProject();
        fileDialog("Open workflow", "Project workflow", choices, "Open").showAndWait()
                .filter(file -> current == gui.getProject()).ifPresent(file -> guard(() -> open(file)));
    }

    private Dialog<String> fileDialog(String title, String prompt, Control field, String action) {
        var dialog = CiUi.<String>dialog();
        dialog.initOwner(stage);
        dialog.setTitle(title);
        CiUi.stepHeader(dialog, title);
        var label = new Label(prompt);
        label.setLabelFor(field);
        var pane = dialog.getDialogPane();
        pane.setContent(new VBox(7, label, field));
        pane.setPrefWidth(480);
        var accept = new ButtonType(action, ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL, accept);
        var button = pane.lookupButton(accept);
        button.setStyle("-fx-background-color:#176d64; -fx-text-fill:white; -fx-font-weight:bold;");
        if (field instanceof TextField input) button.disableProperty().bind(input.textProperty().map(String::isBlank));
        dialog.setResultConverter(t -> t != accept ? null : field instanceof TextField input
                ? input.getText() : (String)((ComboBox<?>)field).getValue());
        return dialog;
    }

    private void refreshRecent() throws IOException {
        recent.getItems().clear();
        var current = gui.getProject();
        if (current != null) {
            var files = new HashSet<>(saved());
            for (var file : WorkflowRecent.read(current.getPath())) {
                if (!files.contains(file)) continue;
                var item = CiUi.item(file);
                item.setOnAction(event -> guard(() -> { if (!isRunning() && discard()) open(file); }));
                recent.getItems().add(item);
            }
        }
        if (recent.getItems().isEmpty()) {
            var empty = new MenuItem("No recent workflows");
            empty.setDisable(true);
            recent.getItems().add(empty);
        }
    }

    private void open(String file) throws IOException {
        var graph=Workflow.read(project().getPath(), file);
        restoreImages(graph);
        resetEditor(graph, file);
        WorkflowRecent.remember(project().getPath(), file);
    }

    private boolean discard() {
        if (!dirty) return true;
        var save = new ButtonType("Save", ButtonBar.ButtonData.YES);
        var discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "Save changes to the current workflow?", save, discard, ButtonType.CANCEL);
        dialog.initOwner(stage);
        dialog.setTitle("Unsaved workflow");
        CiUi.stepHeader(dialog, "Unsaved workflow");
        CiUi.decorate(dialog.getDialogPane());
        var chosen = dialog.showAndWait().orElse(ButtonType.CANCEL);
        if (chosen == save) guard(() -> save(false));
        return chosen == discard || chosen == save && !dirty;
    }

    private Project<BufferedImage> project() {
        var project = gui.getProject();
        if (project == null || project.getPath() == null) throw new IllegalStateException("Open a local QuPath project first.");
        return project;
    }

    private List<ProjectImageEntry<BufferedImage>> selectedImages() { return images; }

    private void refreshImages() {
        images = List.of();
        var project = gui.getProject();
        if (project != null && gui.getImageData() != null) {
            var entry = project.getEntry(gui.getImageData());
            if (entry != null) images = List.of(entry);
        }
    }

    private static JsonElement savedSelection(Workflow graph) {
        return graph.steps().stream().filter(s -> s.kind()==Workflow.Kind.INPUT)
                .map(s -> s.settings().get("projectImages")).filter(Objects::nonNull).findFirst().orElse(null);
    }

    // Only desktop workflows with an explicit project selection restore it.
    // Headless and MCP callers always supply their own input list.
    private void restoreImages(Workflow graph) {
        var source=graph.steps().stream().filter(s -> s.kind()==Workflow.Kind.INPUT).findFirst();
        if(source.isEmpty() || !source.get().settings().has("projectImages")) {
            refreshImages();
            return;
        }
        var entries=new LinkedHashMap<String,ProjectImageEntry<BufferedImage>>();
        for(var entry:project().getImageList())entries.put(entry.getID(),entry);
        var selected=new ArrayList<ProjectImageEntry<BufferedImage>>();
        for(var item:source.get().settings().getAsJsonArray("projectImages")){
            var saved=item.getAsJsonObject();
            var entry=entries.get(saved.get("id").getAsString());
            if(entry==null || !entry.getImageName().equals(saved.get("name").getAsString())){
                images=List.of();
                return;
            }
            if(!selected.contains(entry))selected.add(entry);
        }
        images=List.copyOf(selected);
    }

    private void chooseImages(Workflow.Step step) {
        var current = project();
        var cleanup = WorkflowImageObjects.Options.read(step.settings());
        CiUi.chooseImages(gui, stage, current.getImageList(), images, cleanup, step.settings().has("projectImages"),
                "Workflow images").ifPresent(chosen -> {
            if (gui.getProject() != current || !workflow.steps().contains(step)) return;
            if (isRunning())
                throw new IllegalStateException("Wait for the current operation before choosing images.");
            ImageGroups.save(current, chosen);
            cancelAudit();
            images = chosen.images();
            if(restored!=null && active==null)restored.set(step,images,null,false);
            if (chosen.cleanup().equals(cleanup) && !chosen.remember() && !step.settings().has("projectImages")) {
                render();
                return;
            }
            updateStep(step.id(), old -> {
                var settings = old.settings().deepCopy();
                if (chosen.remember())
                    settings.add("projectImages",Workflow.JSON.toJsonTree(images.stream()
                            .map(i -> Map.of("id",i.getID(),"name",i.getImageName())).toList()));
                else settings.remove("projectImages");
                settings.addProperty("deleteDetections", chosen.cleanup().detections());
                settings.addProperty("deleteAnnotations", chosen.cleanup().annotations());
                return new Workflow.Step(old.id(), old.kind(), old.x(), old.y(), settings, old.bypass());
            });
        });
    }

    private boolean testing() { return trial!=null && trial.busy(); }
    private boolean isRunning() { return testing() || active != null && active.running(); }

    private void resetReview(){
        cancelAudit();
        trialPanel=false;
        if(trial!=null){trial.discard();trial=null;}
        if(endpoint!=null)endpoint.trialImages(Map.of());
    }

    private void cancelAudit(){
        if(trial!=null)trialStale=true;
        if(auditor!=null)auditor.interrupt();
        auditor=null;
        audit=null;
    }

    private void checkInputs(){
        if(isRunning())return;
        var owner=project();
        var graph=workflow;
        var entries=List.copyOf(images);
        cancelAudit();
        audit=new JsonObject();audit.addProperty("status","Checking inputs…");
        render();
        auditor=Thread.ofVirtual().name("ci-workflow-preflight").unstarted(()->{
            var task=Thread.currentThread();
            try{
                var last=new long[]{0};
                var result=WorkflowAudit.inspect(graph,owner,entries,task::isInterrupted,text->{
                    if(System.nanoTime()-last[0]<200_000_000L)return;
                    last[0]=System.nanoTime();
                    Platform.runLater(()->{if(auditor==task){audit.addProperty("status",text);render();}});
                });
                Platform.runLater(()->{
                    if(auditor==task){auditor=null;audit=result;render();}
                });
            }catch(Exception|LinkageError failure){
                Platform.runLater(()->{
                    if(auditor==task){auditor=null;audit.addProperty("status","Check failed · "+detail(failure));render();}
                });
            }
        });
        auditor.start();
    }

    private void test(JsonObject options){
        if(isRunning()||viewedRun!=null)throw new IllegalStateException("Return to an idle, current workflow first.");
        var request=Workflow.JSON.fromJson(options,WorkflowTrial.Request.class);
        var owner=project();
        var graphCopy=workflow;
        var entries=List.copyOf(images);
        if(graphCopy.step(request.source()).kind()==Workflow.Kind.INPUT) {
            var entry=entries.stream().filter(e->e.getID().equals(request.entry())).findFirst()
                    .orElseThrow(()->new IllegalArgumentException("Choose a project image first."));
            WorkflowImageObjects.requireSaved(gui,owner,List.of(entry),"testing the workflow");
        }
        if(trial!=null)trial.discard();
        cancelAudit();
        var job=new WorkflowTrial();
        trial=job;
        trialStale=false;
        updateProgress();
        Thread.ofVirtual().name("ci-workflow-trial").start(()->job.execute(graphCopy,owner,entries,request,
                ()->Platform.runLater(()->{if(trial==job)updateProgress();})));
    }

    private void trialResult(String id)throws Exception{
        if(trial==null || testing())return;
        if(trial.report(id)!=null) {
            if(workflow.step(id).kind()==Workflow.Kind.CONFLUENCE)WorkflowRun.showConfluenceResults(gui,stage,trial.report(id));
            else WorkflowRun.showQualityResults(gui,stage,trial.report(id));
        }else if(trial.result(id)!=null)WorkflowRun.showResults(gui,stage,trial.result(id),workflow.step(id).kind());
    }

    private void reviewState(JsonObject data){
        if(audit!=null)data.add("audit",audit);
        data.addProperty("auditing",auditor!=null);
        if(trial!=null){
            var state=trial.state();
            state.addProperty("stale",trialStale);
            data.add("trial",state);
            endpoint.trialImages(trial.photos());
        }else endpoint.trialImages(Map.of());
        var choices=new JsonArray();
        for(var entry:images){
            var v=new JsonObject();
            v.addProperty("id",entry.getID());v.addProperty("name",entry.getImageName());
            choices.add(v);
        }
        data.add("imageChoices",choices);
        if(selection!=null)workflow.steps().stream().filter(s->s.id().equals(selection)).findFirst().ifPresent(s->
            data.add("inspector",WorkflowInspection.describe(s)));
        if(trialPanel && gui.getImageData()!=null && gui.getProject()!=null){
            var obj=gui.getImageData().getHierarchy().getSelectionModel().getSelectedObject();
            var entry=gui.getProject().getEntry(gui.getImageData());
            if(entry!=null && obj!=null && obj.isAnnotation() && obj.hasROI() && obj.getROI().isArea()){
                var roi=obj.getROI();
                int x=(int)Math.floor(roi.getBoundsX()),y=(int)Math.floor(roi.getBoundsY());
                data.add("roi",Workflow.JSON.toJsonTree(Map.of("entry",entry.getID(),"x",x,"y",y,
                        "width",(int)Math.ceil(roi.getBoundsX()+roi.getBoundsWidth())-x,
                        "height",(int)Math.ceil(roi.getBoundsY()+roi.getBoundsHeight())-y)));
            }
        }
    }


    private boolean analysisReady() {
        if (isRunning() || viewedRun!=null || trialPanel || testing()) return false;
        if (active!=null) return active.sameSelection(images) && active.canRerunAnalysis(workflow)
                && active.canUseName(savedName==null?name.getText():savedName);
        return savedMeasurements!=null && savedName!=null && savedMeasurements.forName(savedName)
                && savedMeasurements.matches(workflow,images);
    }

    private void rerunAnalysis() {
        if (!analysisReady())
            throw new IllegalStateException("Run the workflow with the current inputs and measurement settings first.");
        var next=active==null
                ? new WorkflowRun(gui,project(),workflow,savedName,images,this::updateProgress,null,savedMeasurements)
                : new WorkflowRun(gui,project(),workflow,savedName==null?name.getText():savedName,images,this::updateProgress,active);
        if (series()!=null) series().close();
        clearPreviewReferences();
        active=next;
        updateProgress();
        active.start();
    }

    private void start(Workflow graph, String workflowName, List<ProjectImageEntry<BufferedImage>> entries) {
        if (viewedRun!=null)throw new IllegalStateException("Return to the current workflow before running.");
        if (isRunning()) throw new IllegalStateException("A workflow is already running.");
        if (trialPanel) throw new IllegalStateException("Close Test before running on the project.");
        var project = project();
        cancelAudit();
        var nextRun=new WorkflowRun(gui,project,graph,workflowName,entries,this::updateProgress);
        if(series()!=null)series().close();
        clearPreviewReferences();
        active=nextRun;
        updateProgress();
        active.start();
    }

    private void clearPreviewReferences(){
        restored=null;
        savedMeasurements=null;
        previousAnalysis.clear();
        historicalMetrics=null;
        if(endpoint!=null)endpoint.previews(Map.of());
    }

    private void updateProgress() {
        arrange.setDisable(isRunning() || viewedRun != null);
        run.setDisable(isRunning());
        stop.setDisable(!isRunning());
        var state = testing()?trial.state():active == null ? new JsonObject() : active.snapshot();
        results.setDisable(viewedRun==null && (!state.has("output") || isRunning()));
        overall.setProgress(state.has("overall") ? state.get("overall").getAsDouble() : 0);
        if(trial!=null && (trialPanel || testing())){
            var report=trial.state();
            overall.setProgress(report.get("overall").getAsDouble());
            status.setText("Test · "+report.get("state").getAsString()+" · "+report.get("detail").getAsString());
        }else if (state.has("state")) {
            String detail = state.get("message").getAsString();
            long percent=Math.min("Running".equals(state.get("state").getAsString())?99:100,Math.round(overall.getProgress()*100));
            status.setText(state.get("state").getAsString()+" · "+percent+"%"
                    + (detail.isBlank() ? "" : " · " + detail));
        }
        render();
    }

    private void render() {
        if(endpoint==null || preparing || !stage.isShowing())return;
        back.setDisable(isRunning()||undo.isEmpty());
        forward.setDisable(isRunning()||redo.isEmpty());
        boolean inputsMatch=analysisReady();
        rerunAnalysis.setDisable(!inputsMatch);
        if(!isRunning())rerunAnalysis.getTooltip().setText(inputsMatch?
                "Run current analysis settings and scripts on saved inputs. Review scripts first.\n"+
                        (active==null?savedMeasurements.scope():active.analysisScope()):
                "Use the same selection, groups, tables and upstream settings as the last full run. CI Analysis scripts require CI Analysis 0.5.20.");
        var available = EnumSet.allOf(Workflow.Kind.class);
        available.removeIf(kind -> !WorkflowRun.available(kind, gui));
        var ports = new HashMap<String,EnumSet<Workflow.Port>>();
        var problems = workflow.inspect(available::contains,ports);
        for (var step : workflow.steps()) {
            var issues = problems.get(step.id());
            if (issues.stream().anyMatch(i -> "error".equals(i.level()))) continue;
            String detail = null;
            if (step.needsSettings()) detail = "Open Settings and configure this step before running.";
            if (step.kind()==Workflow.Kind.INPUT && images.isEmpty())
                detail = step.settings().has("projectImages") ? "Check the saved image names and select the images again." : "Choose at least one project image.";
            if (detail!=null) {
                var updated = new ArrayList<>(issues);
                updated.addFirst(new Workflow.Issue("setup",detail));
                problems.put(step.id(), updated);
            }
        }
        var first = problems.values().stream().flatMap(List::stream)
                .filter(issue -> issue.level().equals("error")).findFirst().orElse(null);
        var needsImages = workflow.has(Workflow.Kind.INPUT) && images.isEmpty();
        var missingSetup=workflow.steps().stream().filter(Workflow.Step::needsSettings).findFirst().orElse(null);
        runs.setDisable(savedName==null || isRunning());
        run.setDisable(trialPanel || viewedRun!=null || isRunning() || needsImages || missingSetup != null || first != null);
        run.setTooltip(trialPanel ? new Tooltip("Use Run test or close the Test panel.") : needsImages ? new Tooltip("Choose project images first.") :
                first!=null ? new Tooltip(first.message()) : missingSetup==null ? null : new Tooltip("Configure "+missingSetup.kind().label+" first."));
        var data = new JsonObject();
        data.addProperty("historical", viewedRun!=null);
        data.addProperty("outputScale",stage.getOutputScaleX());
        data.addProperty("editorVersion",editorVersion);
        data.addProperty("pasteVersion",pasteVersion);
        data.add("pastedSteps",Workflow.JSON.toJsonTree(pastedSteps));
        reviewState(data);
        data.add("availableKinds", Workflow.JSON.toJsonTree(available));
        var categories = new JsonObject();
        for (var kind : Workflow.Kind.values()) categories.addProperty(kind.name(), kind.category());
        data.add("categories", categories);
        var canvas = new JsonObject();
        var nodes = new JsonArray();
        for (var step : workflow.steps()) {
            var node = new JsonObject();
            node.addProperty("id", step.id());
            node.addProperty("kind", step.kind().name());
            node.addProperty("missing", !available.contains(step.kind()));
            if(step.kind()==Workflow.Kind.DECONVOLVE && !step.adapterSettings().isEmpty() && !step.bypass()
                    && available.contains(step.kind()) && !isRunning())
                node.addProperty("metadataStatus",metadataStatus(step));
            node.addProperty("x", step.x());
            node.addProperty("y", step.y());
            node.addProperty("configured", !step.needsSettings() && (step.kind()!=Workflow.Kind.INTERACTIVE_ANALYSIS || !step.adapterSettings().isEmpty()));
            node.add("activeOutputs", Workflow.JSON.toJsonTree(ports.get(step.id())));
            if(DataConnections.needsMeasurement(step) && step.settings().get("measurement") instanceof JsonPrimitive field)
                node.addProperty("requiredMeasurement",field.getAsString());
            if (step.kind().offersRetention()) node.addProperty("keepOutputInProject", step.keepOutputInProject());
            node.addProperty("canBypass", step.kind().canBypass());
            node.addProperty("canRemove", !step.kind().isSource()
                    || workflow.steps().stream().filter(other -> other.kind().isSource()).count() > 1);
            if (step.kind() == Workflow.Kind.HCS_PLATE && step.settings().get("wells") instanceof JsonObject wells)
                node.addProperty("hcsWells", wells.asMap().values().stream().filter(value -> value.isJsonObject()
                        && value.getAsJsonObject().get("selected") instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean()).count());
            if(step.kind()==Workflow.Kind.HCS_PLATE) node.add("wellChoices",Workflow.JSON.toJsonTree(WorkflowAudit.wells(step)));
            node.addProperty("customScript",!step.bypass() && (step.kind()==Workflow.Kind.GROOVY || step.kind()==Workflow.Kind.ANALYSIS));
            node.addProperty("bypass", step.bypass());
            if (step.kind() == Workflow.Kind.INPUT) {
                node.add("deleteDetections", step.settings().get("deleteDetections"));
                node.add("deleteAnnotations", step.settings().get("deleteAnnotations"));
            }
            node.add("inputs", Workflow.JSON.toJsonTree(step.kind().inputs()));
            node.add("outputs", Workflow.JSON.toJsonTree(step.outputs()));
            node.add("issues", Workflow.JSON.toJsonTree(problems.getOrDefault(step.id(), List.of())));
            nodes.add(node);
        }
        canvas.add("editor",Workflow.JSON.toJsonTree(workflow.editor()));
        if(series()!=null) data.add("previews",series().snapshot(endpoint));
        else endpoint.previews(Map.of());
        canvas.add("steps", nodes);
        canvas.add("links", Workflow.JSON.toJsonTree(workflow.links()));
        data.addProperty("session",opening);
        data.add("workflow", canvas);
        data.add("arrangeOrder", Workflow.JSON.toJsonTree(workflow.layoutOrder()));
        if (selection != null) data.addProperty("selection", selection);
        data.addProperty("imageCount", images.size());
        if (active != null) {
            data.add("run", active.snapshot());
            data.addProperty("earlierRun", !active.matchesGraph(workflow) || !active.sameSelection(images));
        }
        else {
            if(historicalMetrics!=null)data.add("historicalMetrics",historicalMetrics);
            data.add("previousAnalysis",Workflow.JSON.toJsonTree(previousAnalysis.keySet()));
            data.addProperty("edited",dirty);
        }
        data.addProperty("dark", qupath.lib.gui.prefs.QuPathStyleManager.getStyleColorScheme() == javafx.application.ColorScheme.DARK);
        endpoint.update(Workflow.JSON.toJson(data));
    }

    private static Button button(String label, Action action) {
        var button = CiUi.button(label);
        button.setOnAction(event -> {
            var window = button.getScene().getWindow();
            try { action.run(); }
            catch (Exception e) {
                var alert = new Alert(Alert.AlertType.ERROR, detail(e)); alert.initOwner(window); alert.show();
            }
        });
        return button;
    }
    private void guard(Action action) {
        try { action.run(); }
        catch (Exception | LinkageError e) { status.setText(detail(e)); }
    }
    @FunctionalInterface private interface Action { void run() throws Exception; }
    private static String detail(Throwable error) {
        if (error instanceof java.lang.reflect.InvocationTargetException && error.getCause() != null) error = error.getCause();
        return error.getMessage() == null ? error.toString() : error.getMessage();
    }

    private void fromCanvas(String message) throws Exception {
        if (!stage.isShowing()) return;
        var args = JsonParser.parseString(message).getAsJsonArray();
        switch (args.get(0).getAsString()) {
            case "editor-fault" -> recoverCanvas("The editor could not update");
            case "guide" -> QuPathGUI.openInBrowser(CiGuide.BASE + "workflow.html#step-" +
                    workflow.step(args.get(1).getAsString()).kind().name().toLowerCase(java.util.Locale.ROOT).replace('_','-'));
            case "spot-time" -> {
                if(series()!=null)series().transport(args.get(1).getAsString(),args.get(2).getAsString(),args.get(3).getAsLong());
            }
            case "preview" -> {
                if(series()!=null)series().select(args.get(1).getAsString(),args.get(2).getAsInt());
                render();
            }
            case "plot-size" -> {
                if(series()!=null && args.get(1).getAsInt()==opening)
                    series().fitPlot(args.get(2).getAsString(),args.get(3).getAsInt(),args.get(4).getAsInt());
            }
            case "check-inputs" -> checkInputs();
            case "cancel-check" -> {cancelAudit();render();}
            case "test-panel" -> {
                trialPanel=args.get(1).getAsBoolean();
                if(!trialPanel && !testing() && active==null && status.getText().startsWith("Test · "))status.setText("");
                updateProgress();
            }
            case "test" -> test(args.get(1).getAsJsonObject());
            case "test-stop" -> {if(testing())trial.cancel();}
            case "test-clear" -> {if(trial!=null&&!testing()){trial.discard();trial=null;status.setText("");updateProgress();}}
            case "test-folder" -> {if(trial!=null && trial.directory()!=null)QuPathGUI.openInBrowser(trial.directory().toUri().toString());}
            case "test-result" -> trialResult(args.get(1).getAsString());
            case "undo" -> history(undo,redo);
            case "redo" -> history(redo,undo);
            case "group" -> subworkflow(args);
            case "box" -> {
                var id=workflow.step(args.get(1).getAsString()).id();
                var box=new CanvasLayout.Box(args.get(2).getAsBoolean(),args.get(3).getAsInt(),args.get(4).getAsInt());
                var steps=workflow.steps();
                if(args.size()==7 && !isRunning())steps=steps.stream().map(s->s.id().equals(id)
                        ?new Workflow.Step(id,s.kind(),position(args.get(5)),position(args.get(6)),s.settings(),s.bypass()):s).toList();
                var next = new Workflow(1,steps,workflow.links(),workflow.editor().box(id,box));
                // commitEdit publishes the graph and its preview URLs in one snapshot.
                if(series()!=null) series().toggle(id,box.preview());
                commitEdit(next,id);
            }
            case "route" -> {
                var points=Arrays.asList(Workflow.JSON.fromJson(args.get(2),CanvasLayout.Point[].class));
                var key=args.get(1).getAsString();
                var view=workflow.editor();
                for(var link:workflow.links())
                    if(CanvasLayout.key(link).equals(key) || DataConnections.data(link) && DataConnections.key(link).equals(key))
                        view=view.route(CanvasLayout.key(link),points);
                commitEdit(workflow.view(view),selection);
            }
            case "select" -> refreshSteps(workflow.step(args.get(1).getAsString()).id());
            case "configure" -> configure(args.get(1).getAsString());
            case "results" -> openResults(args.get(1).getAsString());
            case "add" -> add(Workflow.Kind.valueOf(args.get(1).getAsString()), position(args.get(2)), position(args.get(3)));
            case "wire","rewire" -> {
                if ("DATA".equals(args.get(3).getAsString())) {
                    if(isRunning())return;
                    var target=args.get(2).getAsString();
                    commitEdit(DataConnections.connect(workflow,args.get(1).getAsString(),target,
                            args.size()==6?args.get(4).getAsString():null,
                            args.size()==6?args.get(5).getAsString():null),target);
                    return;
                }
                var port=Workflow.Port.valueOf(args.get(3).getAsString());
                var old=args.size()==6?new Workflow.Link(args.get(4).getAsString(),args.get(5).getAsString(),port):null;
                connect(args.get(1).getAsString(),args.get(2).getAsString(),port,old);
            }
            case "unwire" -> {
                if ("DATA".equals(args.get(3).getAsString())) {
                    if(!isRunning())commitEdit(DataConnections.disconnect(workflow,args.get(1).getAsString(),
                            args.get(2).getAsString()),selection);
                    return;
                }
                var link = new Workflow.Link(args.get(1).getAsString(), args.get(2).getAsString(),
                        Workflow.Port.valueOf(args.get(3).getAsString()));
                changed(new Workflow(1, workflow.steps(), workflow.links().stream().filter(it -> !it.equals(link)).toList()), selection);
            }
            case "remove" -> removeSteps(Set.of(args.get(1).getAsString()));
            case "delete-selection" -> removeSteps(selectedIds(args.get(1).getAsJsonArray()));
            case "copy-selection", "duplicate-selection", "paste-selection" -> {
                if (isRunning() || viewedRun!=null) return;
                switch (args.get(0).getAsString()) {
                    case "copy-selection" -> clipboard=StepSelection.copy(workflow,selectedIds(args.get(1).getAsJsonArray()));
                    case "duplicate-selection" -> pasteSelection(StepSelection.copy(workflow,selectedIds(args.get(1).getAsJsonArray())),args);
                    default -> pasteSelection(clipboard,args);
                }
            }
            case "bypass" -> updateStep(args.get(1).getAsString(), node ->
                    new Workflow.Step(node.id(), node.kind(), node.x(), node.y(), node.settings(), !node.bypass()));
            case "keep-output" -> updateStep(args.get(1).getAsString(), node -> {
                var keep = args.get(2);
                if (!node.kind().offersRetention() || !keep.isJsonPrimitive() || !keep.getAsJsonPrimitive().isBoolean())
                    throw new IllegalArgumentException("Invalid output-retention setting.");
                var settings = node.settings().deepCopy();
                settings.add(Workflow.KEEP_OUTPUT, keep);
                return new Workflow.Step(node.id(), node.kind(), node.x(), node.y(), settings, node.bypass());
            });
            case "move" -> updateStep(args.get(1).getAsString(), node ->
                    new Workflow.Step(node.id(), node.kind(), position(args.get(2)), position(args.get(3)), node.settings(), node.bypass()));
            case "arrange" -> arrangeSteps(args.get(1).getAsJsonArray(), args.get(2).getAsJsonObject(),
                    args.get(3).getAsJsonObject(), args.get(4).getAsBoolean());
            case "move-group" -> {
                if (isRunning() || viewedRun != null) return;
                var ids = selectedIds(args.get(1).getAsJsonArray());
                commitEdit(CanvasLayout.moveTogether(workflow,ids,args.get(2).getAsDouble(),
                        args.get(3).getAsDouble()),selection);
            }
            case "snap" -> arrangeSteps(args.get(1).getAsJsonArray(), null, null, false);
            case "route-only" -> {
                if (isRunning() || viewedRun != null) return;
                var layout = workflow.editor();
                var routes = routesFrom(args.get(1).getAsJsonObject(), layout.routes());
                commitEdit(workflow.view(new CanvasLayout(layout.boxes(), routes, layout.groups())), selection);
            }
            default -> throw new IllegalArgumentException("Unknown workflow editor action.");
        }
    }

    private Map<String,List<CanvasLayout.Point>> routesFrom(JsonObject supplied,
            Map<String,List<CanvasLayout.Point>> previous) {
        // Routing alone only updates visible edges. Leave links inside collapsed groups alone.
        var routes = new LinkedHashMap<>(previous);
        for (var link : workflow.links()) {
            var key = CanvasLayout.key(link);
            var route = DataConnections.data(link) && supplied.has(DataConnections.key(link))
                    ? DataConnections.key(link) : key;
            if (!supplied.has(route)) continue;
            var points = Workflow.JSON.fromJson(supplied.get(route), CanvasLayout.Point[].class);
            if (points.length == 0) routes.remove(key);
            else routes.put(key,List.of(points));
        }
        return routes;
    }

    private void arrangeSteps(JsonArray positions, JsonObject routes, JsonObject sizes, boolean group) {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing the graph.");
        var byId = new HashMap<String, JsonArray>();
        for (var item : positions) {
            var coordinates = item.getAsJsonArray();
            if (coordinates.size() != 3 || byId.put(coordinates.get(0).getAsString(), coordinates) != null)
                throw new IllegalArgumentException("Invalid step positions.");
        }
        if (byId.size() != workflow.steps().size() || workflow.steps().stream().anyMatch(step -> !byId.containsKey(step.id())))
            throw new IllegalArgumentException("The graph changed. Click Auto Arrange again.");
        var updated = workflow.steps().stream().map(step -> {
            var point = byId.get(step.id());
            return new Workflow.Step(step.id(), step.kind(), position(point.get(1)), position(point.get(2)),
                    step.settings(), step.bypass());
        }).toList();
        // Grid activation aligns cards. Leave stored bends at their exact socket and lane coordinates.
        var layout = workflow.editor();
        if (routes != null) {
            var nextRoutes = routesFrom(routes, Map.of());
            var boxes = new LinkedHashMap<>(layout.boxes());
            for (var step : updated) {
                if (!sizes.has(step.id())) continue;
                var box = Workflow.JSON.fromJson(sizes.get(step.id()), CanvasLayout.Box.class);
                var old = boxes.get(step.id());
                if (box.preview() != (old != null && old.preview()))
                    throw new IllegalStateException("Preview settings changed. Click Auto Arrange again.");
                boxes.put(step.id(), box);
            }
            layout = new CanvasLayout(boxes, nextRoutes, group ? AutoArrangeDialog.groupRelated(workflow) : layout.groups());
        }
        commitEdit(new Workflow(1, updated, workflow.links(), layout), selection);
    }

    private void openResults(String id) throws ReflectiveOperationException {
        var kind = workflow.step(id).kind();
        if(active==null){
            var archive=previousAnalysis.get(id);
            if(archive!=null && kind==Workflow.Kind.CONFLUENCE){
                WorkflowRun.showConfluenceResults(gui,stage,archive);
                return;
            }
            if(archive!=null && kind==Workflow.Kind.HCS_PLATE_QUALITY){
                WorkflowRun.showQualityResults(gui,stage,archive);
                return;
            }
            if(archive!=null && (kind.analysisArchive()||kind==Workflow.Kind.TRACKASTRA))
                WorkflowRun.showResults(gui,stage,archive,kind);
            return;
        }
        if (kind == Workflow.Kind.HCS_PLATE_QUALITY || kind == Workflow.Kind.CONFLUENCE) {
            var report = active.qualityReport(id);
            if (report == null) throw new IllegalStateException("This step has no report.");
            if (kind == Workflow.Kind.CONFLUENCE) WorkflowRun.showConfluenceResults(gui, stage, report);
            else WorkflowRun.showQualityResults(gui, stage, report);
            return;
        }
        if (!kind.analysisArchive() && kind != Workflow.Kind.TRACKASTRA) return;
        var archive = active.resultsArchive(id);
        if (archive == null) throw new IllegalStateException("This step has no analysis results.");
        WorkflowRun.showResults(gui, stage, archive,kind);
    }

    private static double position(JsonElement element) {
        return Math.clamp(element.getAsDouble(), 0, 8000);
    }

    private static Object mcp(String action, Class<?>[] types, Object... args) throws Exception {
        try {
            return Class.forName("qupath.ext.cimcp.CIMcpServer", true, WorkflowWindow.class.getClassLoader())
                    .getMethod(action, types).invoke(null, args);
        } catch (ClassNotFoundException e) {
            throw new IOException("Install the separate CI MCP Server extension to use Local MCP.", e);
        }
    }

    private void register() throws Exception {
        JsonArray schema;
        try (var stream=Objects.requireNonNull(WorkflowWindow.class.getResourceAsStream("mcp-tools.json"))) {
            schema=Workflow.JSON.fromJson(new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8),JsonArray.class);
        }
        BiFunction<String, JsonObject, JsonElement> handler = (tool, args) -> {
            try {
                var expected = gui.getProject();
                var task = new FutureTask<JsonElement>(() -> {
                    if (gui.getProject() != expected) throw new IllegalStateException("The active QuPath project changed.");
                    return handle(tool, args);
                });
                Platform.runLater(task);
                try { return task.get(15, TimeUnit.SECONDS); }
                catch (java.util.concurrent.TimeoutException | InterruptedException error) {
                    task.cancel(false);
                    if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                    throw error;
                }
            } catch (Exception e) { throw new IllegalStateException(detail(e.getCause() == null ? e : e.getCause()), e); }
        };
        mcpRegistration = (AutoCloseable)mcp("register", new Class<?>[]{String.class, JsonArray.class, BiFunction.class},
                "workflow", schema, handler);
        mcp("start", new Class<?>[]{QuPathGUI.class}, gui);
    }
    private void unregister() {
        if (mcpRegistration == null) return;
        guard(mcpRegistration::close);
        mcpRegistration = null;
    }

    private JsonElement handle(String tool, JsonObject args) throws Exception {
        var project = project();
        return switch (tool) {
            case "workflow_context" -> Workflow.JSON.toJsonTree(Map.of("images", project.getImageList().stream()
                    .map(entry -> Map.of("id", entry.getID(), "name", entry.getImageName(), "image_group", ImageGroups.name(entry))).toList(), "workflows", saved(),
                    "selected_image_ids", selectedImages().stream().map(ProjectImageEntry::getID).toList(),
                    "step_kinds", Arrays.stream(Workflow.Kind.values()).filter(kind -> WorkflowRun.available(kind, gui)).map(kind -> Map.of(
                            "kind", kind.name(), "label", kind.label, "inputs", kind.inputs(), "outputs", kind.outputs())).toList()));
            case "workflow_list" -> Workflow.JSON.toJsonTree(saved());
            case "workflow_read" -> Workflow.JSON.toJsonTree(Workflow.read(project.getPath(), args.get("name").getAsString()));
            case "workflow_validate" -> {
                var graph = Workflow.read(project.getPath(), args.get("name").getAsString());
                var issues = graph.issues(kind -> WorkflowRun.available(kind, gui));
                for (var step : graph.steps()) {
                    if (!WorkflowRun.available(step.kind(), gui)) continue;
                    var problem = WorkflowRun.settingsProblem(step);
                    if (problem == null) continue;
                    var details = new ArrayList<>(issues.get(step.id()));
                    details.add(new Workflow.Issue("error", problem));
                    issues.put(step.id(), details);
                }
                yield Workflow.JSON.toJsonTree(issues);
            }
            case "workflow_save" -> {
                var name = args.get("name").getAsString();
                var path = Workflow.file(project.getPath(), name);
                if (Files.exists(path) && (!args.has("replace") || !args.get("replace").getAsBoolean()))
                    throw new IllegalArgumentException("The workflow already exists. Set replace to true to update it.");
                var definition = Objects.requireNonNull(Workflow.JSON.fromJson(args.getAsJsonObject("workflow"), Workflow.class));
                var existing = Files.exists(path) ? Workflow.read(path) : null;
                definition.withRetentionDefaults(existing).save(project.getPath(), name);
                yield Workflow.JSON.toJsonTree(Map.of("saved", path.getFileName().toString()));
            }
            case "workflow_run" -> {
                var path = Workflow.file(project.getPath(), args.get("name").getAsString());
                var filename = path.getFileName().toString();
                var next = Workflow.read(path);
                if (next.has(Workflow.Kind.HCS_PLATE))
                    throw new IllegalStateException("HCS Plate selects images by well. Review the selected wells and start the workflow in QuPath with Run workflow.");
                var ids = args.getAsJsonArray("image_ids");
                if (selectedImages().size() > 1 || ids.size() > 1)
                    throw new IllegalStateException("Multiple images are selected. Start the workflow in QuPath with Run workflow.");
                if (ids.size() != 1)
                    throw new IllegalArgumentException("Choose one project image to run a workflow through MCP.");
                var id = ids.get(0).getAsString();
                var entries = project.getImageList().stream().filter(entry -> entry.getID().equals(id)).toList();
                if (entries.size() != 1) throw new IllegalArgumentException("Unknown project image ID.");
                if (dirty) throw new IllegalStateException("Save the workflow editor before running an MCP workflow.");
                start(next, filename, entries);
                images = entries;
                replace(next, filename);
                WorkflowRecent.remember(project.getPath(), filename);
                yield active.snapshot();
            }
            case "workflow_status" -> testing()?trial.state():active == null ? Workflow.JSON.toJsonTree(Map.of("state", "Idle")) : active.snapshot();
            case "workflow_cancel" -> {
                if(testing())trial.cancel();
                else if (active != null) {active.cancel();active.series.close();}
                yield Workflow.JSON.toJsonTree(Map.of("stop_requested", isRunning()));
            }
            default -> throw new IllegalArgumentException("Unknown workflow tool.");
        };
    }
}
