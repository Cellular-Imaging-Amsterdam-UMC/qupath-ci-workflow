package qupath.ext.ciworkflow;

import com.google.gson.*;
import javafx.application.Platform;
import javafx.geometry.Insets;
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
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

public final class WorkflowWindow {
    private final QuPathGUI gui;
    private final Stage stage = new Stage();
    private final TextField name = new TextField("Workflow");
    private List<ProjectImageEntry<BufferedImage>> images = List.of();
    private String selection;
    private final WebView graph = new WebView();
    private final Label status = new Label();
    private final ProgressBar overall = new ProgressBar(0);
    private final Button run = CiUi.button("Run workflow");
    private final Button stop = CiUi.button("Stop");
    private final Button results = CiUi.button("Open results");
    private final MenuButton recent = new MenuButton("Recent");
    private Workflow workflow = Workflow.example();
    private WorkflowRun active;
    private GraphEndpoint endpoint;
    private boolean dirty;
    private AutoCloseable mcpRegistration;


    WorkflowWindow(QuPathGUI gui) {
        this.gui = gui;
        stage.initOwner(gui.getStage());
        stage.setTitle("CI Workflow");
        WorkflowIcon.apply(stage);
        stage.setMinWidth(720);
        stage.setMinHeight(520);
        name.setPromptText("Workflow name");
        name.setAccessibleText("Workflow name");
        name.setPrefColumnCount(15);
        name.setId("workflow-name");
        name.textProperty().addListener((obs, previous, current) -> dirty = true);
        recent.setId("workflow-recent");
        recent.setOnShowing(event -> guard(this::refreshRecent));
        var newButton = button("New", () -> { if (!isRunning() && discard()) resetEditor(Workflow.example(), "Workflow"); });
        var load = button("Open…", this::chooseFile);
        var save = button("Save", this::save);
        var mcp = button("Local MCP…", () -> mcp("show", new Class<?>[]{QuPathGUI.class}, gui));
        var help = button("AI Help", () -> WorkflowHelp.show(gui, stage));
        run.setId("workflow-run");
        run.setOnAction(event -> guard(() -> start(workflow, name.getText(), selectedImages())));
        stop.setOnAction(event -> { if (active != null) active.cancel(); });
        results.setOnAction(event -> guard(() -> {
            var report = active.snapshot();
            if (report.has("output")) QuPathGUI.openInBrowser(java.nio.file.Path.of(report.get("output").getAsString()).toUri().toString());
        }));
        stop.setDisable(true);
        results.setDisable(true);
        var heading = new Label("CI Workflow");
        heading.getStyleClass().add("workflow-title");
        status.setWrapText(true);
        status.setId("workflow-status");
        overall.setMaxWidth(Double.MAX_VALUE);
        overall.setId("workflow-progress");
        var spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        var identity = new HBox(9, WorkflowIcon.view(28), heading, spacer, help, mcp);
        identity.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        var controls = new HBox(8, name, newButton, load, recent, save);
        var header = new VBox(9, identity, controls);
        header.getStyleClass().add("workflow-header");
        var actions = new HBox(8, results, stop, run);
        actions.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);
        run.getStyleClass().add("workflow-run");
        var footer = new VBox(7, overall, status, actions);
        footer.getStyleClass().add("workflow-footer");
        var root = new BorderPane(graph, header, null, footer, null);
        var scene = new Scene(root, 1210, 690);
        scene.getStylesheets().add(WorkflowWindow.class.getResource("workspace.css").toExternalForm());
        stage.setScene(scene);
        WorkflowWindowSize.remember(stage, gui.getStage());
        CiUi.decorate(root);
        stage.setOnCloseRequest(event -> {
            if (isRunning() || !discard()) event.consume();
        });
        stage.setOnHidden(event -> {
            closeStepWindows();
            unregister();
            if (endpoint != null) {
                guard(endpoint::close);
                endpoint = null;
                graph.getEngine().load(null);
            }
        });
        gui.projectProperty().addListener((obs, previous, current) -> {
            if (active != null) active.cancel();
            active = null;
            refreshImages();
            replace(Workflow.example(), "Workflow");
            updateProgress();
        });
        graph.getEngine().setJavaScriptEnabled(true);
        graph.setContextMenuEnabled(false);
        graph.getEngine().locationProperty().addListener((obs, before, after) -> {
            if (endpoint != null && !after.isEmpty() && !after.equals(endpoint.page()))
                graph.getEngine().getLoadWorker().cancel();
        });
        qupath.lib.gui.prefs.QuPathStyleManager.selectedStyleProperty().addListener((obs, before, after) -> render());
        refreshImages();
        replace(workflow, "Workflow");
    }

    void show() {
        stage.show();
        stage.toFront();
        if (endpoint == null) guard(this::startGraph);
        if (mcpRegistration == null) guard(this::register);
    }

    private void startGraph() throws IOException {
        try (var html = WorkflowWindow.class.getResourceAsStream("graph/index.html")) {
            if (html == null) throw new IOException("The Rete graph bundle is missing from this JAR.");
            endpoint = new GraphEndpoint(html.readAllBytes(), message ->
                    Platform.runLater(() -> guard(() -> fromCanvas(message))));
        }
        render();
        graph.getEngine().load(endpoint.page());
    }

    private void closeStepWindows() {
        for (var window : List.copyOf(javafx.stage.Window.getWindows())) {
            if (window instanceof Stage child && child.getOwner() == stage && child.isShowing()) child.hide();
        }
    }

    private void resetEditor(Workflow next, String label) {
        closeStepWindows();
        active = null;
        replace(next, label);
        updateProgress();
    }

    private void replace(Workflow next, String label) {
        workflow = next;
        name.setText(label);
        dirty = false;
        refreshSteps(null);
    }

    private void changed(Workflow next, String id) {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing the graph.");
        workflow = next;
        dirty = true;
        refreshSteps(id);
    }

    private void refreshSteps(String id) {
        selection = id;
        render();
    }

    private void add(Workflow.Kind kind, double x, double y) {
        if (kind == Workflow.Kind.INPUT) throw new IllegalArgumentException("There is already an image input.");
        var list = new ArrayList<>(workflow.steps());
        var id = kind.name().toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 6);
        list.add(new Workflow.Step(id, kind, x, y, null));
        changed(new Workflow(1, list, workflow.links()), id);
    }

    private void connect(String from, String to, Workflow.Port port) {
        if (!workflow.step(from).kind().outputs().contains(port) || !workflow.step(to).kind().inputs().contains(port))
            throw new IllegalArgumentException("Connect ports with the same data type.");
        var list = new ArrayList<>(workflow.links());
        list.add(new Workflow.Link(from, to, port));
        changed(new Workflow(1, workflow.steps(), list), to);
    }

    private void removeStep(String id) {
        var step = workflow.step(id);
        if (step.kind() == Workflow.Kind.INPUT || isRunning()) return;
        var links = workflow.links().stream().filter(link -> link.source().equals(id) || link.target().equals(id)).toList();
        var dialog = new Alert(Alert.AlertType.CONFIRMATION,
                "Remove " + step.kind().label + " and its " + links.size() + " connection(s)?",
                ButtonType.OK, ButtonType.CANCEL);
        dialog.setTitle("Remove workflow step");
        dialog.initOwner(stage);
        CiUi.decorate(dialog.getDialogPane());
        if (dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK)
            changed(new Workflow(1, workflow.steps().stream().filter(value -> !value.id().equals(id)).toList(),
                    workflow.links().stream().filter(link -> !links.contains(link)).toList()), null);
    }

    private void updateStep(String id, java.util.function.UnaryOperator<Workflow.Step> update) {
        changed(new Workflow(1, workflow.steps().stream().map(step -> step.id().equals(id) ? update.apply(step) : step)
                .toList(), workflow.links()), id);
    }

    private void configure(String id) throws Exception {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing settings.");
        var step = workflow.step(id);
        if (step.kind() == Workflow.Kind.INPUT) { chooseImages(); return; }
        var entry = images.isEmpty() ? null : images.getFirst();
        if (entry == null && step.kind() != Workflow.Kind.SAVE_RESULTS)
            throw new IllegalArgumentException("Select a project image to configure this step.");
        var project = project();
        var data = step.kind() == Workflow.Kind.SAVE_RESULTS ? null : entry.readImageData();
        try (var server = data == null ? null : data.getServer()) {
            var settings = WorkflowRun.configure(gui, stage, step, data);
            if (settings != null && stage.isShowing() && gui.getProject() == project && workflow.steps().contains(step))
                updateStep(id, old -> new Workflow.Step(id, old.kind(), old.x(), old.y(), settings, old.bypass()));
        }
    }

    private void save() throws IOException {
        if (isRunning()) throw new IllegalStateException("Finish or stop the run before saving the editor.");
        workflow.save(project().getPath(), name.getText().strip());
        dirty = false;
        var file = Workflow.file(project().getPath(), name.getText().strip()).getFileName().toString();
        WorkflowRecent.remember(project().getPath(), file);
        status.setText("Saved " + file);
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
        var dialog = new ChoiceDialog<>(files.getFirst(), files);
        dialog.initOwner(stage);
        dialog.setTitle("Open workflow");
        dialog.showAndWait().ifPresent(file -> guard(() -> open(file)));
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
        resetEditor(Workflow.read(project().getPath(), file), file);
        WorkflowRecent.remember(project().getPath(), file);
    }

    private boolean discard() {
        if (!dirty) return true;
        var save = new ButtonType("Save", ButtonBar.ButtonData.YES);
        var discard = new ButtonType("Discard", ButtonBar.ButtonData.NO);
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "Save changes to the current workflow?", save, discard, ButtonType.CANCEL);
        dialog.initOwner(stage);
        dialog.setTitle("Unsaved workflow");
        CiUi.decorate(dialog.getDialogPane());
        var chosen = dialog.showAndWait().orElse(ButtonType.CANCEL);
        if (chosen == save) guard(this::save);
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

    private void chooseImages() {
        var current = project();
        CiUi.chooseImages(gui, stage, current.getImageList(), images, "Workflow images",
                "Move the images you want to process to the right-hand list.").ifPresent(chosen -> {
            if (gui.getProject() != current) return;
            images = chosen;
            render();
        });
    }

    private boolean isRunning() { return active != null && active.running(); }

    private void start(Workflow graph, String workflowName, List<ProjectImageEntry<BufferedImage>> entries) {
        if (isRunning()) throw new IllegalStateException("A workflow is already running.");
        var project = project();
        if (gui.getImageData() != null && gui.getImageData().isChanged() && entries.contains(project.getEntry(gui.getImageData())))
            throw new IllegalStateException("Save the active image before starting the workflow.");
        active = new WorkflowRun(gui, project, graph, workflowName, entries, this::updateProgress);
        updateProgress();
        active.start();
    }

    private void updateProgress() {
        run.setDisable(isRunning());
        stop.setDisable(!isRunning());
        var state = active == null ? new JsonObject() : active.snapshot();
        results.setDisable(!state.has("output") || isRunning());
        overall.setProgress(state.has("overall") ? state.get("overall").getAsDouble() : 0);
        if (state.has("state")) {
            String detail = state.get("message").getAsString();
            status.setText(state.get("state").getAsString() + " · " + Math.round(overall.getProgress() * 100) + "%"
                    + (detail.isBlank() ? "" : " · " + detail));
        }
        render();
    }

    private void render() {
        var problems = workflow.issues();
        var first = problems.values().stream().flatMap(List::stream)
                .filter(issue -> issue.level().equals("error")).findFirst().orElse(null);
        run.setDisable(isRunning() || images.isEmpty() || first != null);
        run.setTooltip(images.isEmpty() ? new Tooltip("Choose project images first.") :
                first == null ? null : new Tooltip(first.message()));
        if (endpoint == null) return;
        var data = new JsonObject();
        var canvas = new JsonObject();
        var nodes = new JsonArray();
        for (var step : workflow.steps()) {
            var node = new JsonObject();
            node.addProperty("id", step.id());
            node.addProperty("kind", step.kind().name());
            node.addProperty("x", step.x());
            node.addProperty("y", step.y());
            node.addProperty("configured", step.kind() == Workflow.Kind.SAVE_RESULTS || !step.settings().isEmpty());
            node.addProperty("canBypass", step.kind().canBypass());
            node.addProperty("bypass", step.bypass());
            node.add("inputs", Workflow.JSON.toJsonTree(step.kind().inputs()));
            node.add("outputs", Workflow.JSON.toJsonTree(step.kind().outputs()));
            node.add("issues", Workflow.JSON.toJsonTree(problems.getOrDefault(step.id(), List.of())));
            nodes.add(node);
        }
        canvas.add("steps", nodes);
        canvas.add("links", Workflow.JSON.toJsonTree(workflow.links()));
        data.add("workflow", canvas);
        if (selection != null) data.addProperty("selection", selection);
        data.addProperty("imageCount", images.size());
        if (active != null) data.add("run", active.snapshot());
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
            case "select" -> refreshSteps(workflow.step(args.get(1).getAsString()).id());
            case "configure" -> configure(args.get(1).getAsString());
            case "results" -> openResults(args.get(1).getAsString());
            case "add" -> add(Workflow.Kind.valueOf(args.get(1).getAsString()), position(args.get(2)), position(args.get(3)));
            case "wire" -> connect(args.get(1).getAsString(), args.get(2).getAsString(), Workflow.Port.valueOf(args.get(3).getAsString()));
            case "unwire" -> {
                var link = new Workflow.Link(args.get(1).getAsString(), args.get(2).getAsString(),
                        Workflow.Port.valueOf(args.get(3).getAsString()));
                changed(new Workflow(1, workflow.steps(), workflow.links().stream().filter(it -> !it.equals(link)).toList()), selection);
            }
            case "remove" -> removeStep(args.get(1).getAsString());
            case "bypass" -> updateStep(args.get(1).getAsString(), node ->
                    new Workflow.Step(node.id(), node.kind(), node.x(), node.y(), node.settings(), !node.bypass()));
            case "move" -> updateStep(args.get(1).getAsString(), node ->
                    new Workflow.Step(node.id(), node.kind(), position(args.get(2)), position(args.get(3)), node.settings(), node.bypass()));
            default -> throw new IllegalArgumentException("Unknown workflow editor action.");
        }
    }

    private void openResults(String id) throws ReflectiveOperationException {
        if (workflow.step(id).kind() != Workflow.Kind.ANALYSIS || active == null) return;
        var archive = active.resultsArchive(id);
        if (archive == null) throw new IllegalStateException("This step has no script results.");
        WorkflowRun.showResults(gui, stage, archive);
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
        var schema = Workflow.JSON.fromJson(new String(Objects.requireNonNull(
                WorkflowWindow.class.getResourceAsStream("mcp-tools.json")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8), JsonArray.class);
        BiFunction<String, JsonObject, JsonElement> handler = (tool, args) -> {
            try {
                var expected = gui.getProject();
                var task = new FutureTask<JsonElement>(() -> {
                    if (gui.getProject() != expected) throw new IllegalStateException("The active QuPath project changed.");
                    return handle(tool, args);
                });
                Platform.runLater(task);
                return task.get(15, TimeUnit.SECONDS);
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
                    .map(entry -> Map.of("id", entry.getID(), "name", entry.getImageName())).toList(), "workflows", saved()));
            case "workflow_list" -> Workflow.JSON.toJsonTree(saved());
            case "workflow_read" -> Workflow.JSON.toJsonTree(Workflow.read(project.getPath(), args.get("name").getAsString()));
            case "workflow_validate" -> {
                var graph = Workflow.read(project.getPath(), args.get("name").getAsString());
                yield Workflow.JSON.toJsonTree(graph.issues());
            }
            case "workflow_save" -> {
                var name = args.get("name").getAsString();
                var path = Workflow.file(project.getPath(), name);
                if (Files.exists(path) && (!args.has("replace") || !args.get("replace").getAsBoolean()))
                    throw new IllegalArgumentException("The workflow already exists. Set replace to true to update it.");
                var definition = Objects.requireNonNull(Workflow.JSON.fromJson(args.getAsJsonObject("workflow"), Workflow.class));
                definition.save(project.getPath(), name);
                yield Workflow.JSON.toJsonTree(Map.of("saved", path.getFileName().toString()));
            }
            case "workflow_run" -> {
                var next = Workflow.read(project.getPath(), args.get("name").getAsString());
                var ids = new LinkedHashSet<String>();
                args.getAsJsonArray("image_ids").forEach(id -> ids.add(id.getAsString()));
                var entries = project.getImageList().stream().filter(entry -> ids.contains(entry.getID())).toList();
                if (entries.size() != ids.size()) throw new IllegalArgumentException("Unknown project image ID.");
                if (dirty) throw new IllegalStateException("Save the workflow editor before running an MCP workflow.");
                start(next, args.get("name").getAsString(), entries);
                replace(next, args.get("name").getAsString());
                WorkflowRecent.remember(project.getPath(), Workflow.file(project.getPath(), args.get("name").getAsString()).getFileName().toString());
                yield active.snapshot();
            }
            case "workflow_status" -> active == null ? Workflow.JSON.toJsonTree(Map.of("state", "Idle")) : active.snapshot();
            case "workflow_cancel" -> {
                if (active != null) active.cancel();
                yield Workflow.JSON.toJsonTree(Map.of("stop_requested", isRunning()));
            }
            default -> throw new IllegalArgumentException("Unknown workflow tool.");
        };
    }
}
