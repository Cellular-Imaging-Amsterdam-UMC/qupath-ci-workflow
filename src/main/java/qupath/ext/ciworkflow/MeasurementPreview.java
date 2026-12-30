package qupath.ext.ciworkflow;

import qupath.lib.projects.ProjectImageEntry;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.*;
import java.util.function.Predicate;

/** Read one saved hierarchy on the preview worker. Never load pixels or calculate new object measurements. */
final class MeasurementPreview {
    record Row(String name,long n,double mean,boolean flag) {}

    static boolean supports(Workflow.Step step){
        return !step.bypass() && (step.kind()==Workflow.Kind.EXTRA_MEASUREMENTS || step.kind()==Workflow.Kind.MEASURE_OBJECTS);
    }

    static List<Row> read(ProjectImageEntry<BufferedImage> entry,Workflow.Step step) throws IOException {
        if(!entry.hasImageData())return List.of();
        var summary=new LinkedHashMap<String,DoubleSummaryStatistics>();
        var flags=new HashSet<String>();
        var include=columns(step,summary,flags);
        var selected=new HashMap<String,Boolean>();
        var assignment=step.kind()==Workflow.Kind.EXTRA_MEASUREMENTS?ObjectAssignment.read(step.adapterSettings()):null;
        for(var obj:WorkflowObjectSettings.measurementObjects(entry.readHierarchy())){
            var list=obj.getMeasurementList();
            for(String key:list.getNames()){
                if(!selected.computeIfAbsent(key,include::test))continue;
                if(assignment!=null && assignment.enabled() && key.startsWith(assignment.prefix()+": ")){
                    String owner=key.equals(assignment.prefix()+": Assigned")?assignment.childStep():assignment.parentStep();
                    if(!owner.isEmpty() && !owner.equals(obj.getMetadata().get("CI Workflow step")))continue;
                }
                double value=list.get(key);
                if(Double.isFinite(value))summary.computeIfAbsent(key,k->new DoubleSummaryStatistics()).accept(value);
            }
        }
        var rows=new ArrayList<Row>();
        summary.forEach((key,stat)->{
            if(stat.getCount()>0)rows.add(new Row(key,stat.getCount(),stat.getAverage(),flags.contains(key)));
        });
        return rows;
    }

    private static Predicate<String> columns(Workflow.Step step,Map<String,DoubleSummaryStatistics> summary,Set<String> flags){
        var config=step.adapterSettings();
        if(step.kind()==Workflow.Kind.MEASURE_OBJECTS){
            boolean shape=WorkflowObjectSettings.flag(config,"shape",true);
            boolean intensity=WorkflowObjectSettings.flag(config,"intensity",true);
            return key->!key.startsWith("Extra: ") && (
                    shape && key.matches("(?i)(.*: )?(Area|Length|Perimeter|Circularity|Solidity|Max diameter|Min diameter|Nucleus/Cell area ratio)( .*|$)")
                    || intensity && key.matches("(?i).*: (Mean|Median|Min|Max|Variance|Std.Dev.)"));
        }
        var options=WorkflowExtraMeasurements.settings(config);
        if(options.assignment().enabled()){
            String prefix=options.assignment().prefix()+": ";
            for(var suffix:List.of("Positive","Count","Assigned")){
                summary.put(prefix+suffix,new DoubleSummaryStatistics());
                if(!suffix.equals("Count"))flags.add(prefix+suffix);
            }
        }
        var assignment=Set.copyOf(summary.keySet());
        return key->{
            if(assignment.contains(key))return true;
            if (options.distance()) for (var rule : options.distances()) {
                if (key.equals(rule.measurementName()+" (µm)") || key.equals(rule.measurementName()+" (px)")) return true;
            }
            if(!key.startsWith("Extra: "))return false;
            var name=key.substring(7);
            if(name.equals("Object index")||name.endsWith(" index"))return false;
            if(name.startsWith("Neighbor ")||name.startsWith("Nearest neighbor")||name.startsWith("Touching ")
                    ||name.startsWith("Shared boundary"))return options.spatial();
            if(name.startsWith("Overlap")||name.startsWith("Spot ")||name.startsWith("Largest overlap")
                    ||name.equals("Centroid in target"))return options.relationships();
            if(name.contains(" × ")||name.contains("Manders "))return options.colocalization();
            if(name.matches(".*: (Sum|MAD|P10|P25|P75|P90|CV|Samples)"))return options.intensity();
            return options.shape();
        };
    }

    private MeasurementPreview(){}
}
