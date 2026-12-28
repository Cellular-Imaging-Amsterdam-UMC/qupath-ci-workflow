package qupath.ext.ciworkflow;

import com.google.gson.JsonParser;
import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import static qupath.ext.ciworkflow.Workflow.*;
import static qupath.ext.ciworkflow.AnimationRecord.*;

/** Small display data, always read from this run. Never infer values from rendered pixels. */
final class AnimationInsights {
    private AnimationInsights(){}
    record Row(String label, double value,String group,String level,String bio,String tech){}
    record Chart(String style,String name,List<Row> values){}
    private static double number(String text){
        try{return Double.parseDouble(text);}catch(RuntimeException ignored){return Double.NaN;}
    }
    private static String value(List<String> cells,int index){
        return index>=0&&index<cells.size()?cells.get(index):"";
    }
    private static String cell(List<String> head,List<String> row,String name){
        return value(row,head.indexOf(name));
    }

    /** Bounded reader for the numeric columns of our report formats. Ignore incomplete tables. */
    private static List<List<String>> csv(InputStream in) throws IOException {
        int max=4_000_000;
        var bytes=in.readNBytes(max+1);
        if(bytes.length>max)return List.of();
        String data=new String(bytes,StandardCharsets.UTF_8).replace("\uFEFF","");
        var rows=new ArrayList<List<String>>();
        var row=new ArrayList<String>();var field=new StringBuilder();boolean quoted=false;
        for(int i=0;i<=data.length();i++){
            char c=i==data.length()?'\n':data.charAt(i);
            if(c=='"'){
                if(quoted && i+1<data.length() && data.charAt(i+1)=='"'){field.append(c);i++;}
                else quoted=!quoted;
            }else if(!quoted && (c==',' || c=='\n')){
                row.add(field.toString().strip());field.setLength(0);
                if(c=='\n'){
                    if(row.size()>1)rows.add(row);
                    row=new ArrayList<>();
                }
            }else if(field.length()<256)field.append(c);
            if(row.size()>128||rows.size()>20000)return List.of();
        }
        return quoted?List.of():rows;
    }

    static List<Chart> measurements(ProjectImageEntry<BufferedImage> entry,Step step)throws IOException{
        return measurements(entry.readHierarchy().getAnnotationObjects(),step);
    }

    static List<Chart> measurements(Collection<qupath.lib.objects.PathObject> objects,Step step){
        var byMetric=new LinkedHashMap<String,TreeMap<Integer,DoubleSummaryStatistics>>();
        var prefix=WorkflowMeasureFrames.settings(step.settings()).prefix();
        for(var obj:objects){
            if(!prefix.equals(obj.getMetadata().get("CI Measure Frames")))continue;
            var list=obj.getMeasurementList();
            int frame=(int)list.get("Frame index");
            if(frame<1)continue;
            for(var key:list.getNames()){
                if(!key.endsWith(" mean")&&!key.endsWith(" peak")&&!key.endsWith(" above threshold percent"))continue;
                if(byMetric.size()>=12&&!byMetric.containsKey(key))continue;
                var v=list.get(key);
                if(Double.isFinite(v))byMetric.computeIfAbsent(key,k->new TreeMap<>())
                        .computeIfAbsent(frame,k->new DoubleSummaryStatistics()).accept(v);
            }
        }
        var charts=new ArrayList<Chart>();
        byMetric.forEach((key,stat)->{
            var points=new ArrayList<Row>();
            stat.forEach((t,s)->points.add(new Row(t.toString(),s.getAverage(),"","","","")));
            if(points.size()>1)charts.add(new Chart("line",key,points));
        });
        return charts;
    }

    static void attach(AnimationRun run,Step step,Ref ref,Map<String,Object> slide,AnimationFrames.Series series)throws IOException{
        if(step.kind()==Kind.MEASURE_FRAMES && !run.legacy){
            try(var zip=new ZipFile(run.run.resolve(FILE).toFile())){
                String path="frames/"+step.id()+"/"+ref.id()+".json";
                if(zip.getEntry(path)!=null)
                    slide.put("signals",GSON.fromJson(AnimationRun.text(zip,path,2_000_000),Chart[].class));
            }
        }
        if(step.kind()==Kind.IMAGE_CHECK && run.folder(step)!=null){
            var file=run.folder(step).resolve("image-check.json");
            if(!AnimationRun.regular(file)||Files.size(file)>4_000_000)return;
            for(var row:JsonParser.parseString(Files.readString(file)).getAsJsonArray()){
                var ob=row.getAsJsonObject();
                if(!ob.get("imageId").getAsString().equals(ref.id()))continue;
                slide.put("decision",ob.get("decision").getAsString());
                slide.put("issues",ob.getAsJsonArray("issues").size());
            }
        }
        if(step.kind()!=Kind.DRIFT_CORRECTION || !ref.file().endsWith(".ome.zarr"))return;
        var path=run.data(ref);
        if(path==null)return;
        var file=path.resolveSibling(path.getFileName().toString().replaceFirst("[.]ome[.]zarr$",".csv"));
        if(!AnimationRun.regular(file))return;
        List<List<String>> rows;
        try(var in=Files.newInputStream(file)){rows=csv(in);}
        if(rows.size()<2)return;
        var head=rows.getFirst();
        var offsets=new TreeMap<Integer,List<Object>>();
        for(var row:rows.subList(1,rows.size())){
            int t=(int)number(cell(head,row,"Frame"))-1;
            double x=number(cell(head,row,"Drift X px")),y=number(cell(head,row,"Drift Y px"));
            double z=number(cell(head,row,"Drift Z planes"));
            if(t<0||!Double.isFinite(x)||!Double.isFinite(y))continue;
            offsets.put(t,List.of(x,y,Double.isFinite(z)?z:0,!cell(head,row,"Review").isBlank()));
        }
        if(offsets.keySet().containsAll(series.t()))slide.put("drift",series.t().stream().map(offsets::get).toList());
    }

    static List<String> actions(Step step){
        var items=new ArrayList<String>();
        if(!Set.of(Kind.EXPORT,Kind.SAVE_RESULTS,Kind.OMERO_RESULTS).contains(step.kind()))return items;
        for(var key:List.of("images","annotations","detectionLabels","annotationMeasurements",
                            "detectionMeasurements","text","tables","plots","movies","pdf","logs")){
            var v=step.settings().get(key);
            if(v==null||!v.isJsonPrimitive()||!v.getAsBoolean())continue;
            items.add(switch(key){
                case "detectionLabels" -> "Detection labels";
                case "annotationMeasurements" -> "Annotation measurements";
                case "detectionMeasurements" -> "Detection measurements";
                case "pdf" -> "PDF report";
                default -> Character.toUpperCase(key.charAt(0))+key.substring(1);
            });
        }
        return items;
    }

    static boolean interesting(Kind kind,String path){
        return switch(kind){
            case INTERACTIVE_ANALYSIS -> path.matches(".*/plot-[0-9]+[.]csv");
            case COMPARE_SEGMENTATIONS -> path.endsWith("/summary.csv");
            case TRACK_ANALYSIS -> path.endsWith("/Timeline.csv");
            case PLATE_ANALYSIS,HCS_PLATE_QUALITY -> path.endsWith("/wells.csv");
            case CONFLUENCE -> path.endsWith("/confluence-fields.csv");
            case TRACKASTRA -> path.endsWith("/counts.csv");
            default -> false;
        };
    }
    static List<Chart> charts(Step step,String title,InputStream in)throws IOException{
        var rows=csv(in);
        if(rows.size()<2)return List.of();
        var head=rows.removeFirst();
        List<Chart> charts=new ArrayList<>();
        switch(step.kind()){
            case INTERACTIVE_ANALYSIS -> {
                if(head.containsAll(List.of("Biological replicate","Condition mean","Level"))){
                    var data=new ArrayList<Row>();
                    for(var row:rows){
                        var level=cell(head,row,"Level");
                        String column=switch(level){
                            case "Field"->"Field value"; case "Technical","Biological","Condition"->level+" mean";
                            default->"";
                        };
                        var v=number(cell(head,row,column));
                        if(Double.isFinite(v))data.add(new Row(level,v,cell(head,row,"Condition"),level,
                                cell(head,row,"Biological replicate"),cell(head,row,"Technical replicate")));
                    }
                    if(!data.isEmpty()&&data.size()<=3000)
                        charts.add(new Chart("design",title.replace(" · replicate summaries",""),data));
                }else if(head.containsAll(List.of("Group","Minutes","N"))&&head.size()==4){
                    column(charts,rows,head,"Minutes",head.getLast(),"Group","line",title+" · min");
                }else if(head.contains("ACF")&&head.size()>2){
                    column(charts,rows,head,head.get(1),"ACF","Image","line","Autocorrelation · "+head.get(1));
                }else if(head.containsAll(List.of("Bin start","Bin end","Count","Group"))){
                    column(charts,rows,head,"Bin start","Count","Group","histogram",title);
                }else if(head.contains("Group")&&head.contains("Image")&&head.size()<=5){
                    var data=new ArrayList<Row>();
                    var positions=new HashMap<String,Integer>();
                    for(var row:rows){
                        String group=cell(head,row,"Group");
                        int n=positions.merge(group,1,Integer::sum);
                        var v=number(value(row,head.size()-1));
                        if(Double.isFinite(v))data.add(new Row(group+" · "+n,v,group,"","",""));
                    }
                    if(!data.isEmpty()&&data.size()<=100)charts.add(new Chart("bars",head.getLast(),data));
                }else if(head.contains("Group")&&(head.contains("Object count")||head.contains("Percent"))){
                    column(charts,rows,head,"Group",head.contains("Percent")?"Percent":"Object count","","bars",title);
                }else if(head.containsAll(List.of("Well","Percent"))){
                    column(charts,rows,head,"Well","Percent","Plate","wells","Positive objects (%)");
                }
            }
            case TRACKASTRA -> column(charts,rows,head,"Frame","Objects","","line","Detections per frame");
            case TRACK_ANALYSIS -> {
                column(charts,rows,head,"Frame","Objects","Series","line","Objects per frame");
                column(charts,rows,head,"Frame","Median speed","Series","line","Median speed");
                column(charts,rows,head,"Frame","confluence_pct","Series","line","Confluence (%)");
            }
            case CONFLUENCE -> column(charts,rows,head,"t","confluence_pct","entry_id","line","Confluence (%)");
            case HCS_PLATE_QUALITY -> {
                for(var key:head)if(key.equals("Cells / measured field")||key.endsWith(" mean intensity"))
                    column(charts,rows,head,"Well",key,"Plate","wells",key);
            }
            case PLATE_ANALYSIS -> {
                for(var key:List.of("Response","Objects","Positive %","Median marker","Response Z"))
                    column(charts,rows,head,"Well",key,"Plate","wells",key);
            }
            case COMPARE_SEGMENTATIONS -> {
                for(var row:rows){
                    var bars=new ArrayList<Row>();
                    for(var key:List.of("A only","Matched","B only")){
                        var v=number(cell(head,row,key));
                        if(Double.isFinite(v))bars.add(new Row(key,v,"","","",""));
                    }
                    if(bars.size()==3)charts.add(new Chart("compare",rows.size()==1?"One-to-one matches":"Image "+(charts.size()+1),bars));
                    if(charts.size()>=24)break;
                }
            }
            default -> {}
        }
        return charts;
    }
    private static void column(List<Chart> charts,List<List<String>> rows,List<String> head,
                               String x,String y,String group,String style,String title){
        if(!head.contains(x)||!head.contains(y))return;
        var series=new LinkedHashMap<String,List<Row>>();
        for(var row:rows){
            var label=cell(head,row,x);
            var v=number(cell(head,row,y));
            if(label.isEmpty()||!Double.isFinite(v))continue;
            String id=cell(head,row,group);
            if(series.size()>=24&&!series.containsKey(id))continue;
            series.computeIfAbsent(id,k->new ArrayList<>()).add(new Row(label,v,"","","",""));
        }
        series.forEach((id,data)->{
            if(charts.size()>=24||data.isEmpty())return;
            if(style.equals("line") && (data.size()<2 || data.stream().map(Row::label).distinct().count()!=data.size()))return;
            if(data.size()>3000)return;
            charts.add(new Chart(style,title+(series.size()>1?" · "+group+" "+id:""),data));
        });
    }
}
