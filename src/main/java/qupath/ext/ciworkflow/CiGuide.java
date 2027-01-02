package qupath.ext.ciworkflow;

import javafx.scene.control.*;
import qupath.lib.gui.QuPathGUI;

final class CiGuide {
    static final String BASE = "https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/";
    static final String GUIDE = BASE + "extensions.html#workflow";

    private static Label badge(String text) {
        var label = new Label(text);
        label.setStyle("-fx-alignment:center;-fx-min-width:18;-fx-min-height:18;-fx-font-size:12px;-fx-font-weight:bold;-fx-background-color:#176d64;-fx-background-radius:5;-fx-text-fill:#d3ffee");
        return label;
    }

    private static MenuItem item(String name, String symbol, Runnable action) {
        var item = new MenuItem(name, badge(symbol));
        item.setOnAction(e -> action.run());
        return item;
    }

    static void install(QuPathGUI gui, Menu menu) {
        var items = menu.getItems();
        menu.getProperties().put("ci.guide", GUIDE);
        items.removeIf(i -> "Open documentation".equals(i.getText()));
        var example = items.stream().filter(i -> "Open example Groovy script".equals(i.getText())).findFirst().orElse(null);
        if (example != null) items.remove(example);
        if (!items.isEmpty() && items.get(items.size()-1) instanceof SeparatorMenuItem) items.remove(items.size()-1);
        validate(menu, "Validate Python environment", () -> python(System.getenv().getOrDefault("QUPATH_FULL_PYTHON","python"), "numpy, scipy, skimage, ngff_zarr, dask.array, zarr, numcodecs"));
        items.add(new SeparatorMenuItem());
        items.add(example != null ? example : item("Open example Groovy script", "G", () -> {
            var editor = gui.getScriptEditor();
            if (editor == null) {
                new Alert(Alert.AlertType.WARNING, "No script editor available.").show();
                return;
            }
            editor.showScript(menu.getText() + " example.groovy", """
                    // https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#workflow
                    def project = getProject()
                    if (project == null) { println 'Open a project first'; return }
                    def folder = project.getPath().parent.resolve('ci-workflows').toFile()
                    folder.listFiles()?.findAll { it.name.endsWith('.json') }?.each { f ->
                        def graph = new com.google.gson.Gson().fromJson(f.getText("UTF-8"), Map.class)
                        println "${f.name} — ${graph.steps*.kind}"
                    }
                    """);
        }));
        items.add(item("Open documentation", "?", () -> QuPathGUI.openInBrowser(GUIDE)));
    }

    static Button stepHelp(Workflow.Kind kind) {
        var help=new Button("");
        styleStepHelp(help,kind);
        help.setOnAction(e->QuPathGUI.openInBrowser(BASE+"workflow.html#step-"+
                kind.name().toLowerCase(java.util.Locale.ROOT).replace('_','-')));
        return help;
    }

    static void styleStepHelp(Button help,Workflow.Kind kind){
        if(help.getId()==null)help.setId("workflow-step-help");
        if(!help.graphicProperty().isBound())help.setGraphic(badge("?"));
        if(!help.contentDisplayProperty().isBound())help.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        if(!help.accessibleTextProperty().isBound())help.setAccessibleText("Help for "+kind.label);
        if(!help.tooltipProperty().isBound()&&help.getTooltip()==null)
            help.setTooltip(new Tooltip("Open "+kind.label+" guide"));
    }

    static Button help() {
        var b = new Button("", badge("?"));
        b.setAccessibleText("Workflow guide");
        b.setTooltip(new Tooltip("Open workflow guide"));
        b.setOnAction(e -> QuPathGUI.openInBrowser(BASE+"workflow.html"));
        return b;
    }

    private static String python(String executable, String modules) throws Exception {
        if (executable == null || executable.isBlank()) throw new java.io.IOException("No Python executable configured.");
        var file = java.nio.file.Files.createTempFile("ci-python-", ".log");
        try {
            var proc = new ProcessBuilder(executable, "-c", "import sys; import " + modules + "; print(sys.executable,sys.version)")
                    .redirectErrorStream(true).redirectOutput(file.toFile()).start();
            if (!proc.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new java.io.IOException("Python check timed out");
            }
            var output = java.nio.file.Files.readString(file);
            if (proc.exitValue()!=0) throw new java.io.IOException(output);
            return "Imports OK · " + modules + "\n" + output;
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    private static void validate(Menu menu, String title, java.util.concurrent.Callable<String> check) {
        var action = item(title, "✓", () -> {});
        action.setOnAction(event -> {
            action.setDisable(true);
            var task = new javafx.concurrent.Task<String>() {
                @Override protected String call() throws Exception { return check.call(); }
            };
            task.setOnSucceeded(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.INFORMATION, task.getValue());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            task.setOnFailed(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.ERROR, task.getException().toString());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            Thread.ofVirtual().start(task);
        });
        menu.getItems().add(action);
    }

}
