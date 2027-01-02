package qupath.ext.ciworkflow;

/* Shared CI control conventions. Project images use QuPath's own selection pane. */
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.dialogs.ProjectDialogs;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

final class CiUi {
    static MenuItem item(String label) { return item(label, iconFor(label)); }

    static MenuItem item(String label, Node graphic) {
        return new MenuItem(label, graphic == null ? iconFor(label) : graphic);
    }

    static Menu menuGroup(String label) {
        var menu = new Menu(label);
        menu.setGraphic(iconFor(label));
        return menu;
    }

    static Button button(String label) {
        var button = new Button(label);
        decorate(button);
        return button;
    }

    static <T> Dialog<T> dialog() {
        var dialog = new Dialog<T>();
        dialog.setDialogPane(new DialogPane() {
            @Override protected Node createButton(ButtonType type) {
                var node = super.createButton(type);
                if (node instanceof ButtonBase button) {
                    decorate(button);
                    ButtonBar.setButtonUniformSize(button, false);
                }
                return node;
            }

            @Override protected Node createButtonBar() {
                var control = super.createButtonBar();
                if (control instanceof ButtonBar bar)
                    bar.setButtonOrder("L_E+U+FBXI_YNCHAO_R");
                return control;
            }
        });
        return dialog;
    }

    static void stepHeader(Dialog<?> dialog, String title) {
        var heading = new Label(title, WorkflowIcon.view(26));
        heading.setGraphicTextGap(9);
        heading.setStyle("-fx-font-weight: bold; -fx-font-size: 1.15em; -fx-padding: 10 12;");
        dialog.getDialogPane().setHeader(heading);
        dialog.setOnShowing(event -> {
            if (dialog.getDialogPane().getScene().getWindow() instanceof javafx.stage.Stage stage) WorkflowIcon.apply(stage);
        });
    }

    /** Normalize native step dialogs only. Leave custom extension windows and confirmations alone. */
    static void styleSettings(javafx.stage.Stage stage, Workflow.Kind kind) {
        if (!stage.isShowing() || !(stage.getScene().getRoot() instanceof DialogPane pane)) return;
        var save = pane.getButtonTypes().stream().filter(t -> "Save step".equalsIgnoreCase(t.getText()))
                .map(pane::lookupButton).filter(Button.class::isInstance).map(Button.class::cast).findFirst().orElse(null);
        if (save == null) return;
        pane.applyCss();
        double oldHeight=pane.prefHeight(pane.getWidth());
        if (pane.getHeader()==null) {
            var icon = new javafx.scene.image.ImageView();
            icon.setFitHeight(26);
            icon.setFitWidth(26);
            icon.setPreserveRatio(true);
            if (!stage.getIcons().isEmpty()) icon.setImage(stage.getIcons().stream()
                    .max(java.util.Comparator.comparingDouble(javafx.scene.image.Image::getWidth)).orElseThrow());
            var title = new Label(kind.label, icon.getImage()==null ? WorkflowIcon.view(26) : icon);
            title.setGraphicTextGap(9);
            title.setStyle("-fx-font-weight:bold; -fx-font-size:1.15em;");
            var help = CiGuide.stepHelp(kind);
            var header = new HBox(12,title,help);
            header.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            header.setStyle("-fx-padding:10 12;");
            pane.setGraphic(null);
            pane.setHeaderText(null);
            pane.setHeader(header);
        }
        // Preserve the actions and documentation URLs of extension-owned headers.
        if(pane.getHeader()!=null)for(var node:pane.getHeader().lookupAll(".button")){
            if(node instanceof Button b && "Help".equalsIgnoreCase(b.getText()))CiGuide.styleStepHelp(b,kind);
        }
        if (!save.textProperty().isBound()) save.setText("Save step");
        for (var type:pane.getButtonTypes()) {
            if (pane.lookupButton(type) instanceof ButtonBase button) {
                decorate(button);
                ButtonBar.setButtonUniformSize(button,false);
            }
        }
        if (pane.lookup(".button-bar") instanceof ButtonBar bar) bar.setButtonOrder("L_E+U+FBXI_YNCHAO_R");
        if (!save.styleProperty().isBound()) save.setStyle("-fx-background-color:#176d64;-fx-text-fill:white;-fx-font-weight:bold;");
        pane.applyCss();
        for (var type:pane.getButtonTypes()) {
            if (pane.lookupButton(type) instanceof ButtonBase button) {
                button.setPrefWidth(javafx.scene.layout.Region.USE_COMPUTED_SIZE);
                button.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
            }
        }
        pane.requestLayout();
        double extra = Math.ceil(pane.prefHeight(pane.getWidth())-oldHeight);
        if (extra>0) {
            var screens=javafx.stage.Screen.getScreensForRectangle(stage.getX(),stage.getY(),stage.getWidth(),stage.getHeight());
            if (!screens.isEmpty()) {
                var bounds=screens.getFirst().getVisualBounds();
                stage.setHeight(Math.min(bounds.getHeight(),stage.getHeight()+extra));
                stage.setY(Math.max(bounds.getMinY(),Math.min(stage.getY(),bounds.getMaxY()-stage.getHeight())));
            }
        }
    }

    static void decorate(ButtonBase button) {
        size(button);
        if (button.getGraphic() == null && button.getText() != null && !button.getText().isBlank()) {
            button.setGraphic(iconFor(button.getText()));
            button.setAccessibleText(button.getText());
            button.setGraphicTextGap(6);
        }
    }

    static void decorate(Node node) {
        if (node instanceof ButtonBase button && !(button instanceof CheckBox) && !(button instanceof RadioButton))
            decorate(button);
        if (node instanceof javafx.scene.Parent parent)
            parent.getChildrenUnmodifiable().forEach(CiUi::decorate);
    }

    static void decorate(DialogPane pane) {
        for (var type : pane.getButtonTypes()) {
            var node = pane.lookupButton(type);
            if (node instanceof ButtonBase button) decorate(button);
        }
        pane.getButtonTypes().addListener((javafx.collections.ListChangeListener<ButtonType>) ignored ->
                javafx.application.Platform.runLater(() -> {
                    for (var type : pane.getButtonTypes())
                        if (pane.lookupButton(type) instanceof ButtonBase button) decorate(button);
                }));
        if (pane.getContent() != null) decorate(pane.getContent());
    }

    record ImageChoice(List<ProjectImageEntry<BufferedImage>> images, WorkflowImageObjects.Options cleanup,
                       Map<ProjectImageEntry<BufferedImage>, String> groups, boolean remember) {}

    static Optional<ImageChoice> chooseImages(QuPathGUI gui, Window owner,
            List<ProjectImageEntry<BufferedImage>> available, List<ProjectImageEntry<BufferedImage>> selected,
            WorkflowImageObjects.Options cleanup, boolean rememberSelection, String title) {
        var pane = ProjectDialogs.createImageChoicePane(gui, available, selected, null);
        pane.setId("workflow-image-picker");
        var groups = new LinkedHashMap<ProjectImageEntry<BufferedImage>, String>();
        for (var entry : available) groups.put(entry, ImageGroups.name(entry));
        var group = new ComboBox<String>();
        group.setId("workflow-group-name");
        group.setEditable(true);
        group.setPromptText("Group name, e.g. Control");
        group.getEditor().setPromptText("Group name, e.g. Control");
        group.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(group, Priority.ALWAYS);
        group.getItems().setAll(groups.values().stream().filter(s -> !s.isBlank()).distinct().sorted().toList());
        var assign = button("Assign group");
        assign.setId("workflow-assign-group");
        var clear = button("Clear group");
        clear.setId("workflow-clear-group");
        var original = pane.getCellFactory();
        pane.setCellFactory(view -> {
            if (!"target-list-view".equals(view.getId())) return original.call(view);
            var cell = new ListCell<ProjectImageEntry<BufferedImage>>() {
                @Override protected void updateItem(ProjectImageEntry<BufferedImage> entry, boolean empty) {
                    super.updateItem(entry, empty);
                    var name = empty || entry == null ? "" : groups.getOrDefault(entry, "");
                    setText(empty || entry == null ? null : entry.getImageName());
                    setTooltip(empty || entry == null ? null : new Tooltip(entry.getImageName()));
                    if (name.isBlank()) setGraphic(null);
                    else {
                        var badge = new Label(name);
                        badge.setStyle("-fx-text-fill: white; -fx-background-color: #176d64; -fx-background-radius: 4; -fx-padding: 2 7;");
                        setGraphic(badge);
                    }
                }
            };
            return cell;
        });
        var hintLabel = new Label("Select images on the right, enter a group and click Assign group. Save step stores groups in the project.");
        hintLabel.setWrapText(true);
        var groupRow = new HBox(8, group, assign, clear);
        groupRow.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        var detections = new CheckBox("Delete all detections");
        detections.setId("workflow-delete-detections");
        detections.setSelected(cleanup.detections());
        var annotations = new CheckBox("Delete all annotations");
        annotations.setId("workflow-delete-annotations");
        annotations.setSelected(cleanup.annotations());
        var remember = new CheckBox("Remember these images in the saved workflow");
        remember.setId("workflow-remember-images");
        remember.setSelected(rememberSelection);
        remember.setTooltip(new Tooltip("Restore this ordered selection by project ID and name. Leave off to use the current image when reopening."));
        var autosave = new Label("Run workflow saves edits to selected open images before applying the deletion options below.");
        autosave.setId("workflow-input-autosave");
        autosave.setWrapText(true);
        var options = new VBox(6, remember, autosave,
                new HBox(16, detections, annotations));
        VBox.setVgrow(pane, Priority.ALWAYS);
        var dialog = CiUi.<ImageChoice>dialog();
        dialog.initOwner(owner);
        dialog.setTitle(title);
        dialog.setResizable(true);
        stepHeader(dialog, title);
        dialog.getDialogPane().setMinWidth(630);
        dialog.getDialogPane().setPrefWidth(780);
        pane.setPrefHeight(285);
        dialog.getDialogPane().setContent(new VBox(10, pane, new Label("Image group"), groupRow, hintLabel,
                new Separator(), options));
        dialog.setOnShown(event -> {
            pane.applyCss();
            var target = (ListView<?>)pane.lookup("#target-list-view");
            var selection = target.getSelectionModel();
            var empty = javafx.beans.binding.Bindings.isEmpty(selection.getSelectedItems());
            assign.disableProperty().bind(empty.or(group.getEditor().textProperty().isEmpty()));
            clear.disableProperty().bind(empty);
            java.util.function.Consumer<String> apply = name -> {
                for (int index : List.copyOf(selection.getSelectedIndices()))
                    groups.put(pane.getTargetItems().get(index), name);
                if (!name.isEmpty() && !group.getItems().contains(name)) group.getItems().add(name);
                target.refresh();
                int count = selection.getSelectedItems().size();
                hintLabel.setText((name.isEmpty() ? "Group cleared" : "Assigned “" + name + "”") + " for "
                        + count + (count == 1 ? " image." : " images.") + " Save step to apply.");
            };
            assign.setOnAction(action -> {
                var name = group.getEditor().getText().strip();
                if (!name.isEmpty()) apply.accept(name);
            });
            group.getEditor().setOnAction(action -> {
                action.consume();
                assign.fire();
            });
            clear.setOnAction(action -> apply.accept(""));
        });
        var save = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CANCEL, save);
        dialog.getDialogPane().lookupButton(save).setId("workflow-save-images");
        dialog.setResultConverter(type -> type == save
                ? new ImageChoice(List.copyOf(pane.getTargetItems()),
                        new WorkflowImageObjects.Options(detections.isSelected(), annotations.isSelected()), Map.copyOf(groups), remember.isSelected())
                : null);
        return dialog.showAndWait();
    }

    // Retained shapes repaint after display scale changes and graphics surface resets.
    // A Canvas drawn once can lose its pixels while the button still reserves the space.
    static Node iconFor(String label) {
        var background = new javafx.scene.shape.Rectangle(18, 18, javafx.scene.paint.Color.web("#176d64"));
        background.setArcWidth(6);
        background.setArcHeight(6);
        var mark = new javafx.scene.shape.SVGPath();
        mark.setContent(iconPath(label.toLowerCase(Locale.ROOT)));
        mark.setFill(null);
        mark.setStroke(javafx.scene.paint.Color.web("#cbf5df"));
        mark.setStrokeWidth(1.35);
        mark.setStrokeLineCap(javafx.scene.shape.StrokeLineCap.ROUND);
        mark.setStrokeLineJoin(javafx.scene.shape.StrokeLineJoin.ROUND);
        var graphic = new javafx.scene.Group(background, mark);
        graphic.setMouseTransparent(true);
        return graphic;
    }

    private static String iconPath(String text) {
        return switch (text) {
            case "new" -> "M4 3H11L14 6V15H4Z M9 7V12 M6.5 9.5H11.5";
            case "recent" -> "M9 3A6 6 0 1 1 8.99 3 M9 6V9L12 11";
            case "route connections only" -> "M3 9H6V14H12V5H15 M2 8H4V10H2Z M14 4H16V6H14Z";
            case "auto arrange", "arrange" -> "M3 7H7V11H3Z M11 3H15V7H11Z M11 11H15V15H11Z M7 9H9 M9 5V13 M9 5H11 M9 13H11";
            case "undo" -> "M7 4L3 8L7 12 M3 8H10Q15 8 15 14";
            case "redo" -> "M11 4L15 8L11 12 M15 8H8Q3 8 3 14";
            case "runs" -> "M3 5H6 M3 9H6 M3 13H6 M9 4L15 9L9 14Z";
            case "ai help" -> "M8 3Q8 9 2 9Q8 9 8 15Q8 9 14 9Q8 9 8 3Z M14 2V6 M12 4H16";
            case "save as…" -> "M8 14L9 11L14 6L16 8L11 13Z M6 14H3V3H11L12 4 M6 3V7H9V3";
            case "export", "bilayers…" -> "M3 11V15H15V11 M9 12V3 M5 7L9 3L13 7";
            case "current workflow" -> "M4 9H9 M9 4V14 M9 4H14 M9 14H14 M3 8H5V10H3Z M13 3H15V5H13Z M13 13H15V15H13Z";
            default -> actionPath(text);
        };
    }

    private static String actionPath(String text) {
        if (text.matches(".*(remove|delete|clear).*")) return "M4 5H14 M7 3H11 M6 7V14H12V7 M9 8V12";
        if (text.contains("pause")) return "M6 4V14 M12 4V14";
        if (text.contains("stop")) return "M5 5H13V13H5Z";
        if (text.contains("run analysis")) return "M3 5L8 9L3 13Z M10 13V9 M13 13V5 M16 13V7";
        if (text.matches(".*(run|train|apply|predict|execute|start).*") && !text.contains("calibrat"))
            return "M6 4L14 9L6 14Z";
        if (text.matches(".*(cancel|close).*")) return "M5 5L13 13 M13 5L5 13";
        if (text.matches(".*(calibrat|measure).*")) return "M3 6H15V12H3Z M6 6V8 M9 6V10 M12 6V8";
        if (text.matches(".*(settings|configure|advanced|preset).*")) return "M4 6H14 M4 12H14 M7 4V8 M11 10V14";
        if (text.matches(".*(mcp|connect).*")) return "M4 4H9V9H4Z M9 9H14V14H9Z";
        if (text.matches(".*(save|export|download).*")) return "M4 4H12L14 6V14H4Z M7 4V7H11V4 M7 14V10H11V14";
        if (!text.contains("reload") && text.matches(".*(choose|select|open|browse|import|load).*")) return "M3 7V4H8L10 6H14V8 M3 7V14H14L16 8H6L4 13";
        if (text.matches(".*(help|documentation).*")) return "M4 4H14V14H4Z M7 7H11 M7 10H11";
        if (text.matches(".*(refresh|restore|reset|undo|reload|recover).*")) return "M14 8A5 5 0 1 0 13 12 M14 4V8H10";
        if (text.matches(".*(copy|duplicate).*")) return "M7 7H14V14H7Z M5 11H4V4H11V5";
        if (text.matches(".*(test|validate|check).*")) return "M4 4H14V14H4Z M6 9L8 11L12 7";
        if (text.matches(".*(compare|preview|view|show|image).*")) return "M3 4H15V14H3Z M5 12L8 9L12 13 M12 7H12.5";
        return "M4 3H14V15H4Z M7 7H11 M7 11H11";
    }

    private static void size(ButtonBase button) {
        button.setMinHeight(33);
        button.setPrefHeight(33);
        button.setMaxHeight(33);
    }
}
