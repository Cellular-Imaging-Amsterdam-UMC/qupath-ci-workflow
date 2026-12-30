package qupath.ext.ciworkflow;

import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.ArrayList;
import java.util.List;

import static qupath.ext.ciworkflow.WorkflowExtraMeasurements.*;
import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

/** Edit independent distance columns together, without redrawing fields when adding a rule. */
final class DistanceEditor {
    final Button add = CiUi.button("Add distance");
    private final VBox rows = new VBox(10);
    final VBox body = new VBox(8, rows, add);
    private final List<Row> rules = new ArrayList<>();

    DistanceEditor(List<DistanceRule> previous) {
        add.setId("workflow-add-distance");
        previous.forEach(this::insert);
        if (rules.isEmpty()) insert(new DistanceRule(ObjectType.CELLS, "", Mode.ANNOTATION_BOUNDARY, "", "Workflow distance"));
    }

    void append() {
        var last = rules.getLast();
        var row = insert(new DistanceRule(last.type.getValue(), last.source.getText(),
                Mode.ANNOTATION_BOUNDARY, "", ""));
        row.name.requestFocus();
    }

    private Row insert(DistanceRule value) {
        var row = new Row(value);
        rules.add(row);
        rows.getChildren().add(row.form);
        row.remove.setOnAction(event -> {
            if (rules.size() <= 1) return;
            rules.remove(row);
            rows.getChildren().remove(row.form);
            updateLabels();
        });
        updateLabels();
        return row;
    }

    private void updateLabels() {
        for (int i = 0; i < rules.size(); i++) {
            var row = rules.get(i);
            row.heading.setText("Distance " + (i + 1));
            row.remove.setDisable(rules.size() == 1);
            row.remove.setAccessibleText("Remove distance " + (i + 1));
        }
    }

    List<DistanceRule> values() { return rules.stream().map(Row::value).toList(); }

    private static final class Row {
        final Label heading = new Label();
        final Button remove = CiUi.button("Remove");
        final ComboBox<ObjectType> type;
        final ComboBox<Mode> mode;
        final TextField source, target, name;
        final VBox form;

        Row(DistanceRule rule) {
            type = combo(ObjectType.values(), rule.objectType());
            mode = combo(Mode.values(), rule.mode());
            source = new TextField(rule.sourceClass());
            target = new TextField(rule.targetClass());
            name = new TextField(rule.measurementName());
            name.setPromptText("Unique column name without units");
            heading.setStyle("-fx-font-weight: bold;");
            var spacer = new Region();
            HBox.setHgrow(spacer, Priority.ALWAYS);
            var title = new HBox(6, heading, spacer, remove);
            title.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            var objects = field("Objects", type);
            objects.setMinWidth(112);
            var method = field("Distance", mode);
            mode.setMinWidth(0);
            HBox.setHgrow(method, Priority.ALWAYS);
            var from = field("Source class (optional)", source);
            var to = field("Target class (optional)", target);
            HBox.setHgrow(from, Priority.ALWAYS);
            HBox.setHgrow(to, Priority.ALWAYS);
            form = new VBox(7, title, new HBox(10, objects, method), new HBox(10, from, to),
                    field("Measurement name", name));
            form.getStyleClass().add("workflow-distance-rule");
            form.setStyle("-fx-padding: 7 9 10 9; -fx-border-color: -fx-box-border; -fx-border-radius: 5;");
        }

        DistanceRule value() {
            return new DistanceRule(type.getValue(), source.getText().strip(), mode.getValue(),
                    target.getText().strip(), name.getText().strip());
        }
    }
}
