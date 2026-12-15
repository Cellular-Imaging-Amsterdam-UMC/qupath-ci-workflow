package qupath.ext.ciworkflow;

import javafx.application.Platform;
import javafx.beans.property.*;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.control.cell.CheckBoxTableCell;
import javafx.scene.layout.*;
import javafx.stage.Stage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Shared size scan for the quick-open menu and multi-run selection. */
final class RunHistory {
    private static final long PENDING=-1, UNKNOWN=-2;
    private static final class Row {
        final Path path;
        final String stamp,kind;
        final BooleanProperty selected=new SimpleBooleanProperty(false);
        final LongProperty bytes=new SimpleLongProperty(PENDING);
        Row(Path path,Path viewed){
            this.path=path;
            stamp=path.getFileName().toString().replace('_',' ');
            String type=Files.exists(path.resolve("error.txt"))?"Error":
                    Files.exists(path.resolve("analysis-only.txt"))?"Analysis only":"";
            kind=path.equals(viewed)?(type.isEmpty()?"Viewing":type+"  ·  Viewing"):type;
        }
    }

    private final List<Row> rows;
    private Thread worker;
    private boolean managing;

    RunHistory(List<Path> paths,Path viewed){
        rows=paths.stream().map(p->new Row(p,viewed)).toList();
    }

    static String size(long bytes){
        if(bytes==PENDING)return "Calculating…";
        if(bytes<0)return "Unavailable";
        if(bytes<1024)return bytes+" B";
        double value=bytes;
        String unit="B";
        for(var next:List.of("KiB","MiB","GiB","TiB","PiB","EiB")){
            if(value<1024)break;
            value/=1024;
            unit=next;
        }
        return String.format(Locale.ROOT,"%.1f %s",value,unit);
    }

    private void scan(){
        if(worker!=null)return;
        var pending=rows.stream().filter(r->r.bytes.get()==PENDING).toList();
        worker=Thread.ofVirtual().name("ci-workflow-run-sizes").start(()->{
            for(var row:pending){
                if(Thread.currentThread().isInterrupted())return;
                try{
                    long n=WorkflowRunDirectory.size(row.path);
                    Platform.runLater(()->row.bytes.set(n));
                }catch(IOException|SecurityException ex){
                    if(Thread.currentThread().isInterrupted())return;
                    Platform.runLater(()->row.bytes.set(UNKNOWN));
                }
            }
        });
    }

    private void stop(){
        if(worker!=null)worker.interrupt();
        worker=null;
    }

    void populate(MenuButton menu,Stage stage,String filename,Consumer<Path> open,java.util.function.BiConsumer<List<Path>,String> delete){
        menu.getItems().clear();
        if(rows.isEmpty()){
            var empty=new MenuItem("No saved runs yet");
            empty.setDisable(true);
            menu.getItems().add(empty);
            return;
        }
        var manage=new MenuItem("Manage runs…",WorkflowIcon.view(16));
        manage.setId("manage-runs");
        manage.setOnAction(e->{
            managing=true;
            Platform.runLater(()->{
                try{
                    if(stage.isShowing())manage(stage,filename,delete);
                }finally{managing=false;stop();}
            });
        });
        menu.getItems().addAll(manage,new SeparatorMenuItem());
        for(var row:rows){
            var item=new MenuItem();
            var label=row.stamp+(row.kind.isBlank()?"":"  ·  "+row.kind)+"  ·  ";
            item.setText(label+size(PENDING));
            row.bytes.addListener((o,b,a)->item.setText(label+size(a.longValue())));
            item.setOnAction(e->open.accept(row.path));
            menu.getItems().add(item);
        }
        menu.setOnHidden(e->{if(!managing)stop();});
        scan();
    }

    private void manage(Stage stage,String filename,java.util.function.BiConsumer<List<Path>,String> delete){
        var dialog=CiUi.<List<Path>>dialog();
        dialog.initOwner(stage);
        dialog.setTitle("Manage runs");
        dialog.setResizable(true);
        CiUi.stepHeader(dialog,"Runs  ·  "+filename.replaceFirst("[.]json$",""));
        var pane=dialog.getDialogPane();
        var action=new ButtonType("Delete selected…",ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CANCEL,action);
        var remove=(Button)pane.lookupButton(action);
        remove.setId("runs-delete-selected");
        remove.setDefaultButton(false);
        ((Button)pane.lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        var table=new TableView<Row>();
        table.setId("runs-table");
        table.setEditable(true);
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        var check=new TableColumn<Row,Boolean>("Select");
        check.setCellValueFactory(c->c.getValue().selected);
        check.setCellFactory(CheckBoxTableCell.forTableColumn(check));
        check.setMinWidth(66);check.setMaxWidth(82);check.setSortable(false);
        var time=new TableColumn<Row,String>("Run");
        time.setCellValueFactory(c->new ReadOnlyStringWrapper(c.getValue().stamp));
        time.setPrefWidth(242);
        var type=new TableColumn<Row,String>("Details");
        type.setCellValueFactory(c->new ReadOnlyStringWrapper(c.getValue().kind));
        type.setPrefWidth(168);
        var bytes=new TableColumn<Row,Number>("Size");
        bytes.setCellValueFactory(c->c.getValue().bytes);
        bytes.setMinWidth(123);
        bytes.setComparator((a,b)->Long.compare(a.longValue(),b.longValue()));
        bytes.setCellFactory(c->new TableCell<>(){
            @Override protected void updateItem(Number n,boolean empty){
                super.updateItem(n,empty);
                setAlignment(Pos.CENTER_RIGHT);
                setText(empty||n==null?null:size(n.longValue()));
                setTooltip(!empty && n!=null && n.longValue()>=0 ? new Tooltip(n+" bytes"):null);
            }
        });
        table.getColumns().setAll(List.of(check,time,type,bytes));
        table.getItems().setAll(rows);
        var all=CiUi.button("Select all");
        var clear=CiUi.button("Select none");
        all.setId("runs-select-all");
        clear.setId("runs-clear");
        var total=new Label();
        var selected=new Label();
        selected.setId("runs-selected-size");
        selected.setStyle("-fx-font-weight: bold;");
        var space=new Region();
        HBox.setHgrow(space,Priority.ALWAYS);
        var bar=new HBox(8,all,clear,space,total);
        bar.setAlignment(Pos.CENTER_LEFT);
        var note=new Label("Size counts files inside each run folder. Project data stored elsewhere is excluded.");
        note.setWrapText(true);
        var body=new VBox(10,bar,table,selected,note);
        body.setPrefSize(655,390);
        VBox.setVgrow(table,Priority.ALWAYS);
        pane.setContent(body);
        Runnable refresh=()->{
            var marked=rows.stream().filter(r->r.selected.get()).toList();
            remove.setDisable(marked.isEmpty());
            clear.setDisable(marked.isEmpty());
            all.setDisable(marked.size()==rows.size());
            total.setText(rows.size()+(rows.size()==1?" run":" runs")+"  ·  "+total(rows));
            selected.setText(marked.size()+" selected  ·  "+total(marked));
        };
        var marking=new boolean[1];
        for(var r:rows){
            r.selected.addListener((o,b,a)->{if(!marking[0])refresh.run();});
            r.bytes.addListener((o,b,a)->{
                refresh.run();
                if(table.getSortOrder().contains(bytes) && rows.stream().noneMatch(i->i.bytes.get()==PENDING))table.sort();
            });
        }
        Consumer<Boolean> mark=value->{
            marking[0]=true;
            rows.forEach(r->r.selected.set(value));
            marking[0]=false;
            refresh.run();
        };
        all.setOnAction(e->mark.accept(true));
        clear.setOnAction(e->mark.accept(false));
        refresh.run();
        scan();
        dialog.setResultConverter(b->b==action?rows.stream().filter(r->r.selected.get()).map(r->r.path).toList():null);
        dialog.showAndWait().filter(list->!list.isEmpty()).ifPresent(paths->delete.accept(paths,total(rows.stream().filter(r->r.selected.get()).toList())));
    }

    private static String total(List<Row> rows){
        long sum=0;
        boolean missing=false;
        for(var row:rows){
            long n=row.bytes.get();
            if(n==PENDING)return size(n);
            if(n==UNKNOWN)missing=true;
            else sum+=n;
        }
        return missing?size(sum)+" + unknown":size(sum);
    }
}
