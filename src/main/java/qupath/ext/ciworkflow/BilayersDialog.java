package qupath.ext.ciworkflow;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Stage;
import qupath.lib.gui.QuPathGUI;

import java.nio.file.*;
import java.util.*;

import static qupath.ext.ciworkflow.Workflow.*;

/** Bundle the current editor snapshot independently from saved workflows and archived runs. */
final class BilayersDialog {
    private static final String TITLE = "Export for Bilayers / BIOMERO";
    private final Stage stage = new Stage();
    private final CheckBox allWells = new CheckBox("Use every acquired well on the new plate");
    private final CheckBox worker = new CheckBox("Use models installed on the worker");
    private final Button save = CiUi.button("Export ZIP…");
    private final Button close = CiUi.button("Close");
    private final Label status = text("");
    private final ProgressIndicator busy = new ProgressIndicator();

    BilayersDialog(Stage owner, Path project, Workflow snapshot, String name) {
        WorkflowBundle.validateSource(snapshot);
        stage.initOwner(owner);
        stage.initModality(Modality.WINDOW_MODAL);
        stage.setTitle(TITLE);
        WorkflowIcon.apply(stage);
        var heading = new Label(TITLE, WorkflowIcon.view(28));
        heading.setGraphicTextGap(9);
        heading.setStyle("-fx-font-weight:bold; -fx-font-size:1.28em;");
        var help = CiUi.button("Help");
        help.setOnAction(e -> QuPathGUI.openInBrowser(CiGuide.BASE + "workflow.html#bilayers-export"));
        var top = new HBox(10,heading,spacer(),help);
        top.setAlignment(Pos.CENTER_LEFT);
        top.setPadding(new Insets(14,18,14,18));
        var active = snapshot.steps().stream().filter(s -> !s.bypass()).toList();
        var input = active.stream().filter(s -> s.kind().isSource()).findFirst().orElseThrow();
        boolean plate = input.kind() == Kind.HCS_PLATE;
        var title = text(name + "   ·   " + active.size() + " active steps");
        title.setStyle("-fx-font-size:1.12em; -fx-font-weight:bold;");
        var body = new VBox(14,title,new Separator(),
                section(plate ? "OMERO plate" : "OMERO images",plate
                        ? "Choose one plate in BIOMERO. The bundle contains no image pixels or local plate path."
                        : "Choose images in BIOMERO. Local image selections and pixels stay in QuPath."));
        body.setPadding(new Insets(8,18,14,18));
        if (plate) {
            var wells = input.settings().getAsJsonObject("wells");
            long count = wells == null ? 0 : wells.asMap().values().stream()
                    .filter(cell -> cell.getAsJsonObject().get("selected").getAsBoolean()).count();
            allWells.setId("bilayers-all-wells");
            allWells.setSelected(count == 0);
            allWells.setDisable(count == 0);
            var note = text("");
            var selected = "Keep the template and " + count + (count == 1 ? " selected well." : " selected wells.") + " Choose a matching plate layout.";
            var every = "The original selection and template will be omitted.";
            note.setText(count == 0 ? every : selected);
            allWells.selectedProperty().addListener((o,b,a) -> note.setText(a ? every : selected));
            body.getChildren().add(new VBox(4,allWells,note));
        }
        var outputs = new LinkedHashSet<String>();
        for (var step : active) {
            if (step.kind().analysisArchive() || step.kind() == Kind.SAVE_RESULTS)
                outputs.add("analysis results");
            if (step.kind() == Kind.EXPORT) {
                for (String key : List.of("images","annotations","detectionLabels","annotationMeasurements","detectionMeasurements")) {
                    if (!step.settings().has(key) || !step.settings().get(key).getAsBoolean()) continue;
                    outputs.add(switch (key) {
                        case "images" -> "OME-Zarr images";
                        case "detectionLabels","annotations" -> "labels";
                        default -> "measurement tables";
                    });
                }
            }
        }
        String products = outputs.isEmpty() ? "Use Export to save images and labels, or add an analysis step for plots and tables." :
                "Configured outputs include " + String.join(", ",outputs) + ".";
        body.getChildren().add(section("Results",products +
                " Choose the optional HTML replay in Bilayers. The worker discards intermediate images and fields regardless of local retention settings."));
        if (WorkflowBundle.hasInstalledModels(snapshot)) {
            worker.setId("bilayers-worker-models");
            var note = text("Include the selected local model files in the ZIP. Large weights can add several gigabytes.");
            worker.selectedProperty().addListener((o,b,a) -> note.setText(a
                    ? "The worker must have matching models under QUPATH_BASE/models. Custom files outside that folder are still copied."
                    : "Include the selected local model files in the ZIP. Large weights can add several gigabytes."));
            body.getChildren().add(new VBox(4,worker,note));
        }
        if (WorkflowBundle.scripts(snapshot))
            body.getChildren().add(section("Executable scripts",
                    "Review scripts for secrets, paths and data before sharing. Only a trusted worker configured to allow scripts can run this bundle."));
        body.getChildren().add(section("Portable package",
                "The .ciworkflow.zip contains the current workflow, required local assets and a checksum manifest. It leaves the original workflow unchanged."));
        var scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        busy.setMaxSize(20,20);
        busy.setVisible(false);
        busy.managedProperty().bind(busy.visibleProperty());
        status.setMaxWidth(Double.MAX_VALUE);
        status.setMinWidth(0);
        HBox.setHgrow(status,Priority.ALWAYS);
        close.setOnAction(e -> stage.close());
        close.setCancelButton(true);
        save.setId("bilayers-save");
        save.setMinWidth(Region.USE_PREF_SIZE);
        save.setDefaultButton(true);
        save.getStyleClass().add("workflow-run");
        save.setOnAction(e -> choose(snapshot,name,project));
        var footer = new HBox(9,busy,status,close,save);
        footer.setAlignment(Pos.CENTER_RIGHT);
        footer.setPadding(new Insets(12,18,12,18));
        var root = new BorderPane(scroll,top,null,footer,null);
        var bounds = Screen.getPrimary().getVisualBounds();
        double width = Math.min(580,bounds.getWidth()*.86);
        var scene = new Scene(root, width, Math.min(460,bounds.getHeight()*.86));
        scene.getStylesheets().add(WorkflowWindow.class.getResource("workspace.css").toExternalForm());
        stage.setScene(scene);
        stage.setMinWidth(Math.min(475,bounds.getWidth()*.8));
        stage.setMinHeight(330);
        stage.setOnCloseRequest(e -> { if (busy.isVisible()) e.consume(); });
        stage.show();
        double bodyHeight = Math.ceil(body.prefHeight(width - 16));
        double chrome = stage.getHeight() - scene.getHeight() + top.getHeight() + footer.getHeight();
        stage.setHeight(Math.min(bodyHeight + chrome + 18, bounds.getHeight() * .88));
    }

    private void choose(Workflow snapshot, String name, Path projectPath) {
        var chooser = new FileChooser();
        chooser.setTitle(TITLE);
        chooser.setInitialFileName(name + ".ciworkflow.zip");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CI Workflow bundle", "*.ciworkflow.zip"));
        var chosen = chooser.showSaveDialog(stage);
        if (chosen == null) return;
        var target = chosen.toPath();
        if (Files.exists(target)) {
            status.setText("Choose a new file to keep the previous bundle.");
            return;
        }
        boolean all = allWells.isSelected(), useWorker = worker.isSelected();
        boolean disabled = allWells.isDisabled();
        setBusy(true);
        status.setText("Packaging workflow and assets…");
        Thread.ofVirtual().name("ci-bilayers-export").start(() -> {
            String result;
            try {
                var root = Files.isDirectory(projectPath) ? projectPath : projectPath.getParent();
                WorkflowBundle.export(snapshot,root,root.resolve("ci-workflows"),target,all,useWorker);
                result = "Saved " + target.getFileName() + " · " + AnimationExport.fileSize(Files.size(target));
            } catch (Exception failure) {
                result = "Export failed. " + Objects.toString(failure.getMessage(),failure.toString());
            }
            var detail = result;
            Platform.runLater(() -> {
                setBusy(false);
                allWells.setDisable(disabled);
                status.setText(detail);
            });
        });
    }

    private void setBusy(boolean value) {
        busy.setVisible(value);
        for (var control : List.of(close,save,worker,allWells)) control.setDisable(value);
    }

    private static Region spacer() {
        var space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        return space;
    }

    private static Label text(String value) {
        var label = new Label(value);
        label.setWrapText(true);
        label.setMinWidth(0);
        return label;
    }

    private static VBox section(String title, String value) {
        var heading = text(title);
        heading.setGraphic(CiUi.iconFor(title.equals("Portable package") ? "Export" : title));
        heading.setGraphicTextGap(6);
        heading.setStyle("-fx-font-weight:bold;");
        return new VBox(5,heading,text(value));
    }
}
