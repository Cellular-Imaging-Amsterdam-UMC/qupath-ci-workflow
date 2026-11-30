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
    private final ListView<ProjectImageEntry<BufferedImage>> images = new ListView<>();
    private final ComboBox<Workflow.Step> steps = new ComboBox<>();
    private final WebView graph = new WebView();
    private final Label status = new Label();
    private final ProgressBar overall = new ProgressBar(0);
    private final Button run = new Button("Run workflow");
    private final Button stop = new Button("Stop");
    private final Button results = new Button("Open results");
    private Workflow workflow = Workflow.example();
    private WorkflowRun active;
    private GraphEndpoint endpoint;
    private boolean dirty;
    private AutoCloseable mcpRegistration;


    WorkflowWindow(QuPathGUI gui) {
        this.gui = gui;
        stage.initOwner(gui.getStage());
        stage.setTitle("CI Workflow");
        stage.setMinWidth(720);
        stage.setMinHeight(520);
        name.setPromptText("Workflow name");
        name.setAccessibleText("Workflow name");
        name.setPrefColumnCount(15);
        name.setId("workflow-name");
        images.setId("workflow-images");
        images.setAccessibleText("Project images to process");
        images.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        images.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(ProjectImageEntry<BufferedImage> entry, boolean empty) {
                super.updateItem(entry, empty);
                setText(empty || entry == null ? null : entry.getImageName());
            }
        });
        images.setPrefHeight(150);
        steps.setAccessibleText("Select workflow step");
        steps.setConverter(new javafx.util.StringConverter<>() {
            @Override public String toString(Workflow.Step step) { return step == null ? "" : step.kind().label + " · " + step.id(); }
            @Override public Workflow.Step fromString(String value) { return null; }
        });
        steps.setOnAction(event -> render());

        var newButton = button("New", () -> { if (discard()) replace(Workflow.example(), "Workflow"); });
        var load = button("Open…", this::chooseFile);
        var save = button("Save", this::save);
        var mcp = button("Local MCP…", () -> mcp("show", new Class<?>[]{QuPathGUI.class}, gui));
        var add = new MenuButton("Add step");
        for (var kind : Workflow.Kind.values()) {
            if (kind == Workflow.Kind.INPUT) continue;
            var item = new MenuItem(kind.label);
            item.setOnAction(event -> guard(() -> add(kind)));
            add.getItems().add(item);
        }
        var configure = button("Settings…", () -> configure(selectedStep().id()));
        var connect = button("Connect…", this::chooseConnection);
        var remove = button("Remove…", this::chooseRemoval);
        run.setId("workflow-run");
        run.setOnAction(event -> guard(() -> start(workflow, selectedImages())));
        stop.setOnAction(event -> { if (active != null) active.cancel(); });
        results.setOnAction(event -> guard(() -> {
            var report = active.snapshot();
            if (report.has("output")) QuPathGUI.openInBrowser(java.nio.file.Path.of(report.get("output").getAsString()).toUri().toString());
        }));
        stop.setDisable(true);
        results.setDisable(true);
        var heading = new Label("CI Workflow");
        heading.getStyleClass().add("workflow-title");
        var projectLabel = new Label("Project images");
        projectLabel.getStyleClass().add("workflow-caption");
        var selectAll = button("Select all", () -> images.getSelectionModel().selectAll());
        var sidebar = new VBox(8, projectLabel, images, selectAll, new Separator(), new Label("Selected step"),
                steps, configure, connect, remove);
        sidebar.setPrefWidth(205);
        sidebar.getStyleClass().add("workflow-sidebar");
        status.setWrapText(true);
        status.setId("workflow-status");
        overall.setMaxWidth(Double.MAX_VALUE);
        overall.setId("workflow-progress");
        var controls = new HBox(8, name, newButton, load, save, add, mcp);
        var header = new VBox(10, heading, controls);
        header.getStyleClass().add("workflow-header");
        var actions = new HBox(8, run, stop, results);
        run.getStyleClass().add("workflow-run");
        var footer = new VBox(7, overall, status, actions);
        footer.getStyleClass().add("workflow-footer");
        var root = new BorderPane(graph, header, sidebar, footer, null);
        var scene = new Scene(root, 1160, 660);
        scene.getStylesheets().add(WorkflowWindow.class.getResource("workspace.css").toExternalForm());
        stage.setScene(scene);
        stage.setOnCloseRequest(event -> {
            if (isRunning() || !discard()) event.consume();
        });
        stage.setOnHidden(event -> {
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
        steps.getItems().setAll(workflow.steps());
        steps.setValue(id == null ? workflow.steps().getFirst() : workflow.step(id));
        render();
    }

    private Workflow.Step selectedStep() {
        var selected = steps.getValue();
        if (selected == null) throw new IllegalArgumentException("Select a workflow step first.");
        return selected;
    }

    private void add(Workflow.Kind kind) {
        var list = new ArrayList<>(workflow.steps());
        var id = kind.name().toLowerCase(Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 6);
        list.add(new Workflow.Step(id, kind, 80 + (list.size() % 4) * 205, 125 + (list.size() / 4) * 155, null));
        changed(new Workflow(1, list, workflow.links()), id);
    }

    private void connect(String from, String to) {
        var list = new ArrayList<>(workflow.links());
        list.add(new Workflow.Link(from, to));
        changed(new Workflow(1, workflow.steps(), list), to);
    }

    private void chooseConnection() {
        var candidates = workflow.steps().stream().filter(step -> step.kind() != Workflow.Kind.ANALYSIS).toList();
        if (candidates.isEmpty()) return;
        var source = new ChoiceDialog<>(candidates.getFirst(), candidates);
        source.setTitle("Connect steps");
        source.setHeaderText("Output step");
        source.initOwner(stage);
        source.showAndWait().ifPresent(from -> {
            var destinations = workflow.steps().stream().filter(step -> step.kind() != Workflow.Kind.INPUT && !step.equals(from)).toList();
            if (destinations.isEmpty()) return;
            var target = new ChoiceDialog<>(destinations.getFirst(), destinations);
            target.setTitle("Connect steps");
            target.setHeaderText("Input step");
            target.initOwner(stage);
            target.showAndWait().ifPresent(to -> connect(from.id(), to.id()));
        });
    }

    private void chooseRemoval() {
        var step = selectedStep();
        var choices = new ArrayList<String>();
        if (step.kind() != Workflow.Kind.INPUT) choices.add("Remove this step");
        var connections = workflow.links().stream().filter(link -> link.source().equals(step.id()) || link.target().equals(step.id())).toList();
        for (var link : connections) choices.add(link.source() + " → " + link.target());
        if (choices.isEmpty()) return;
        var dialog = new ChoiceDialog<>(choices.getFirst(), choices);
        dialog.setTitle("Remove from workflow");
        dialog.initOwner(stage);
        dialog.showAndWait().ifPresent(choice -> {
            if (choice.equals("Remove this step")) {
                changed(new Workflow(1, workflow.steps().stream().filter(value -> !value.equals(step)).toList(),
                       workflow.links().stream().filter(link -> !connections.contains(link)).toList()), null);
            } else {
                var link = connections.get(choices.indexOf(choice) - (step.kind() == Workflow.Kind.INPUT ? 0 : 1));
                changed(new Workflow(1, workflow.steps(), workflow.links().stream().filter(value -> !value.equals(link)).toList()), step.id());
            }
        });
    }

    private void configure(String id) throws Exception {
        if (isRunning()) throw new IllegalStateException("Stop the run before editing settings.");
        var step = workflow.step(id);
        if (step.kind() == Workflow.Kind.INPUT) { images.requestFocus(); return; }
        var entry = images.getSelectionModel().getSelectedItem();
        if (entry == null) throw new IllegalArgumentException("Select a project image to configure this step.");
        var data = entry.readImageData();
        try (var server = data.getServer()) {
            var settings = WorkflowRun.configure(gui, step, data);
            if (settings != null) changed(new Workflow(1, workflow.steps().stream().map(it -> it.id().equals(id)
                    ? new Workflow.Step(id, step.kind(), step.x(), step.y(), settings) : it).toList(), workflow.links()), id);
        }
    }

    private void save() throws IOException {
        if (isRunning()) throw new IllegalStateException("Finish or stop the run before saving the editor.");
        workflow.save(project().getPath(), name.getText().strip());
        dirty = false;
        status.setText("Saved " + Workflow.file(project().getPath(), name.getText().strip()).getFileName());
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
        dialog.showAndWait().ifPresent(file -> guard(() -> replace(Workflow.read(project().getPath(), file), file)));
    }

    private boolean discard() {
        if (!dirty) return true;
        var dialog = new Alert(Alert.AlertType.CONFIRMATION, "Discard the changes to this workflow?", ButtonType.OK, ButtonType.CANCEL);
        dialog.initOwner(stage);
        return dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    private Project<BufferedImage> project() {
        var project = gui.getProject();
        if (project == null || project.getPath() == null) throw new IllegalStateException("Open a local QuPath project first.");
        return project;
    }

    private List<ProjectImageEntry<BufferedImage>> selectedImages() {
        return List.copyOf(images.getSelectionModel().getSelectedItems());
    }

    private void refreshImages() {
        var project = gui.getProject();
        images.getItems().setAll(project == null ? List.of() : project.getImageList());
        if (project != null && gui.getImageData() != null) {
            var entry = project.getEntry(gui.getImageData());
            if (entry != null) images.getSelectionModel().select(entry);
        }
    }

    private boolean isRunning() { return active != null && active.running(); }

    private void start(Workflow graph, List<ProjectImageEntry<BufferedImage>> entries) {
        if (isRunning()) throw new IllegalStateException("A workflow is already running.");
        var project = project();
        if (gui.getImageData() != null && gui.getImageData().isChanged() && entries.contains(project.getEntry(gui.getImageData())))
            throw new IllegalStateException("Save the active image before starting the workflow.");
        active = new WorkflowRun(gui, project, graph, entries, this::updateProgress);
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
            node.addProperty("configured", !step.settings().isEmpty());
            nodes.add(node);
        }
        canvas.add("steps", nodes);
        canvas.add("links", Workflow.JSON.toJsonTree(workflow.links()));
        data.add("workflow", canvas);
        if (steps.getValue() != null) data.addProperty("selection", steps.getValue().id());
        if (active != null) data.add("run", active.snapshot());
        data.addProperty("dark", qupath.lib.gui.prefs.QuPathStyleManager.getStyleColorScheme() == javafx.application.ColorScheme.DARK);
        endpoint.update(Workflow.JSON.toJson(data));
    }

    private static Button button(String label, Action action) {
        var button = new Button(label);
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
        var args = JsonParser.parseString(message).getAsJsonArray();
        switch (args.get(0).getAsString()) {
            case "select" -> steps.setValue(workflow.step(args.get(1).getAsString()));
            case "configure" -> configure(args.get(1).getAsString());
            case "wire" -> connect(args.get(1).getAsString(), args.get(2).getAsString());
            case "move" -> {
                var id = args.get(1).getAsString();
                var selected = workflow.step(id);
                var x = Math.max(0, args.get(2).getAsDouble());
                var y = Math.max(0, args.get(3).getAsDouble());
                changed(new Workflow(1, workflow.steps().stream().map(step -> step.id().equals(id)
                        ? new Workflow.Step(id, selected.kind(), x, y, selected.settings()) : step).toList(),
                        workflow.links()), id);
            }
            default -> throw new IllegalArgumentException("Unknown workflow editor action.");
        }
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
                start(next, entries);
                replace(next, args.get("name").getAsString());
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
