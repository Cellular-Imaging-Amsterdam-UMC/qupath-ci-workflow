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
            var help = button("Help");
            help.setOnAction(e -> QuPathGUI.openInBrowser(CiGuide.BASE+"workflow.html#step-"+
                    kind.name().toLowerCase(Locale.ROOT).replace('_','-')));
            var header = new HBox(12,title,help);
            header.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            header.setStyle("-fx-padding:10 12;");
            pane.setGraphic(null);
            pane.setHeaderText(null);
            pane.setHeader(header);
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
            WorkflowImageObjects.Options cleanup, boolean rememberSelection, String title, String hint) {
        var pane = ProjectDialogs.createImageChoicePane(gui, available, selected, hint);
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
        var options = new VBox(6, remember, new Label("Delete objects from the chosen images at the start of each run"),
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

    static Node iconFor(String label) {
        var icon = new javafx.scene.canvas.Canvas(18, 18);
        icon.setMouseTransparent(true);
        var g = icon.getGraphicsContext2D();
        g.setFill(javafx.scene.paint.Color.web("#176d64"));
        g.fillRoundRect(0, 0, 18, 18, 6, 6);
        g.setStroke(javafx.scene.paint.Color.web("#cbf5df"));
        g.setFill(javafx.scene.paint.Color.web("#cbf5df"));
        g.setLineWidth(1.35);
        g.setLineCap(javafx.scene.shape.StrokeLineCap.ROUND);
        var text = label.toLowerCase(Locale.ROOT);
        if (text.matches(".*(run|train|apply|predict|execute|start).*") && !text.contains("calibrat")) {
            g.fillPolygon(new double[]{6, 13, 6}, new double[]{4.5, 9, 13.5}, 3);
        } else if (text.matches(".*(stop|pause).*")) {
            if (text.contains("pause")) {
                g.fillRoundRect(5, 4.5, 3, 9, 1, 1);
                g.fillRoundRect(10, 4.5, 3, 9, 1, 1);
            } else g.fillRoundRect(5, 5, 8, 8, 2, 2);
        } else if (text.matches(".*(remove|delete|clear).*")) {
            g.strokeRoundRect(6, 6.5, 6, 7.5, 1, 1);
            g.strokeLine(4.5, 5, 13.5, 5);
            g.strokeLine(7.5, 3.5, 10.5, 3.5);
        } else if (text.matches(".*(cancel|close).*")) {
            g.strokeOval(4, 4, 10, 10);
            g.strokeLine(7, 7, 11, 11);
            g.strokeLine(7, 11, 11, 7);
        } else if (text.matches(".*(calibrat|measure).*")) {
            g.strokeRoundRect(3.5, 6, 11, 6, 1.5, 1.5);
            for (int x = 6; x <= 12; x += 3) g.strokeLine(x, 6, x, x == 9 ? 10 : 8.5);
        } else if (text.matches(".*(settings|configure|advanced|preset).*")) {
            g.strokeLine(4, 6, 14, 6);
            g.strokeLine(4, 12, 14, 12);
            g.fillOval(6, 4, 4, 4);
            g.fillOval(9, 10, 4, 4);
        } else if (text.matches(".*(mcp|connect).*")) {
            g.strokeRoundRect(4, 4, 5, 5, 1.5, 1.5);
            g.strokeRoundRect(9, 9, 5, 5, 1.5, 1.5);
            g.strokeLine(8, 10, 10, 8);
        } else if (text.matches(".*(save|export|download).*")) {
            g.strokeRoundRect(4.5, 4, 9, 10, 2, 2);
            g.strokeLine(7, 4, 7, 7);
            g.strokeLine(7, 7, 11, 7);
            g.strokeRoundRect(7, 10, 4, 4, 1, 1);
        } else if (text.matches(".*(choose|select|open|browse|import|load).*")) {
            g.strokeRoundRect(3.5, 6, 11, 8, 1.5, 1.5);
            g.strokeLine(3.5, 6, 5.5, 4);
            g.strokeLine(5.5, 4, 9, 4);
            g.strokeLine(9, 4, 10, 6);
        } else if (text.matches(".*(help|documentation).*")) {
            g.strokeRoundRect(4.5, 4, 9, 10, 1.5, 1.5);
            g.strokeLine(7, 7, 11, 7);
            g.strokeLine(7, 10, 11, 10);
        } else if (text.matches(".*(refresh|restore|reset|undo|reload).*")) {
            g.strokeArc(4, 4, 10, 10, 45, 285, javafx.scene.shape.ArcType.OPEN);
            g.strokeLine(12.5, 4, 14, 7.5);
            g.strokeLine(14, 7.5, 10.5, 7.5);
        } else if (text.matches(".*(copy|duplicate).*")) {
            g.strokeRoundRect(7, 7, 7, 7, 1.5, 1.5);
            g.strokeLine(4.5, 11, 4.5, 4.5);
            g.strokeLine(4.5, 4.5, 11, 4.5);
        } else if (text.matches(".*(test|validate|check).*")) {
            g.strokeRoundRect(4, 4, 10, 10, 2, 2);
            g.strokeLine(6, 9, 8.2, 11);
            g.strokeLine(8.2, 11, 12, 7);
        } else if (text.matches(".*(compare|preview|view|show|image).*")) {
            g.strokeRoundRect(3.5, 4, 11, 10, 2, 2);
            g.fillOval(10, 6, 2.5, 2.5);
            g.strokeLine(5, 12, 8, 9);
            g.strokeLine(8, 9, 12.5, 13);
        } else {
            g.strokeRoundRect(4.5, 3.5, 9, 11, 1.5, 1.5);
            g.strokeLine(7, 7.5, 11, 7.5);
            g.strokeLine(7, 10.5, 11, 10.5);
        }
        return icon;
    }

    private static void size(ButtonBase button) {
        button.setMinHeight(33);
        button.setPrefHeight(33);
        button.setMaxHeight(33);
    }
}
