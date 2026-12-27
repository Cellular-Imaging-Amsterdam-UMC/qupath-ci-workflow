package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.index.strtree.STRtree;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.interfaces.ROI;

import java.util.*;
import java.util.function.BooleanSupplier;
import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

final class ObjectAssignment {
    enum Target {
        CELLS, NUCLEI, CYTOPLASM, ANNOTATIONS, DETECTIONS;
        public String toString(){return label(this);}
    }
    enum Rule {
        CENTROID, MAX_OVERLAP;
        public String toString(){return this==CENTROID?"Centre pixel inside target":"Largest overlap area";}
    }
    record Options(boolean enabled,Target target,Rule rule,String childStep,String parentStep,String childClass,
                   String parentClass,String prefix,int minimum,boolean classify,String childLabel) {
        Options {
            if(enabled && (prefix.isBlank() || minimum<1 || prefix.length()>64))
                throw new IllegalArgumentException("Enter a short measurement name and a minimum count of at least one.");
            if(enabled && target==Target.DETECTIONS && childStep.equals(parentStep) && childClass.equals(parentClass))
                throw new IllegalArgumentException("Distinguish source and target detections by class or segmentation step.");
            if(enabled && classify && ((!childClass.isBlank()&&!childLabel.isBlank())||!parentClass.isBlank()))
                throw new IllegalArgumentException("Use step filters instead of class filters when assigning new classes.");
        }
    }

    static Options read(JsonObject config){
        var a=config.has("assignment")?config.getAsJsonObject("assignment"):new JsonObject();
        double count=Objects.requireNonNullElse(number(a,"minimum"),1.0);
        if(count!=Math.rint(count)||count>Integer.MAX_VALUE||count<1)throw new IllegalArgumentException("Use a positive whole number for minimum count.");
        return new Options(flag(a,"enabled",false),choice(a,"target",Target.CELLS),choice(a,"rule",Rule.CENTROID),
                text(a,"childStep",""),text(a,"parentStep",""),text(a,"childClass",""),text(a,"parentClass",""),
                text(a,"prefix","Assigned objects"),(int)count,flag(a,"classify",false),text(a,"childLabel",""));
    }

    static final class Form {
        final CheckBox enabled=new CheckBox("Assign detections to cells or other objects");
        final CheckBox classify=new CheckBox("Classify targets by positivity and label detections");
        final ComboBox<Target> target;
        final ComboBox<Rule> rule;
        final ComboBox<String> from,to;
        final TextField sourceClass,targetClass,prefix,minimum,childLabel;
        final VBox body;
        Form(JsonObject config,Options old){
            var names=WorkflowObjectSettings.names(config,"_segmentationSteps");
            enabled.setSelected(old.enabled());
            classify.setSelected(old.classify());
            target=combo(Target.values(),old.target());
            rule=combo(Rule.values(),old.rule());
            from=steps(names,old.childStep(),config);
            to=steps(names,old.parentStep(),config);
            sourceClass=new TextField(old.childClass());
            targetClass=new TextField(old.parentClass());
            prefix=new TextField(old.prefix());
            minimum=new TextField(Integer.toString(old.minimum()));
            childLabel=new TextField(old.childLabel());
            childLabel.disableProperty().bind(classify.selectedProperty().not());
            var details=new VBox(7,note("Each non-cell detection can match one target on the same Z and T plane. Leave filters empty to include all."),
                    field("Detection step",from),field("Detection class filter",sourceClass),field("Target region",target),
                    field("Target step",to),field("Target class filter",targetClass),field("Assignment rule",rule),
                    field("Measurement prefix",prefix),field("Minimum count for a positive target",minimum),
                    classify,field("New detection class (optional)",childLabel),
                    note("Connect Measurements to Interactive Analysis. Choose the Positive measurement for group percentages or a plate heatmap."));
            details.managedProperty().bind(enabled.selectedProperty());
            details.visibleProperty().bind(enabled.selectedProperty());
            body=new VBox(8,enabled,details);
        }
        private ComboBox<String> steps(List<String> names,String value,JsonObject config){
            var box=new ComboBox<String>();
            box.setEditable(true);box.setMaxWidth(Double.MAX_VALUE);
            var labels=config.getAsJsonObject("_stepLabels");
            box.setCellFactory(view -> new ListCell<>() {
                @Override protected void updateItem(String id,boolean empty) {
                    super.updateItem(id,empty);
                    setText(empty || id==null ? null : id.isBlank()?"All steps":
                            labels!=null && labels.has(id)?labels.get(id).getAsString()+" · "+id:id);
                }
            });
            box.getItems().add("");box.getItems().addAll(names);
            box.setValue(value);box.getEditor().setPromptText("All steps");
            return box;
        }
        Options value(){
            try {
                return new Options(enabled.isSelected(),target.getValue(),rule.getValue(),from.getEditor().getText().strip(),
                        to.getEditor().getText().strip(),sourceClass.getText().strip(),targetClass.getText().strip(),
                        prefix.getText().strip(),enabled.isSelected()?Integer.parseInt(minimum.getText().strip()):1,
                        classify.isSelected(),childLabel.getText().strip());
            } catch(NumberFormatException e){throw new IllegalArgumentException("Use a whole number for minimum count.");}
        }
    }

    private record Region(PathObject object,ROI outer,ROI exclude) {
        boolean contains(double x,double y){return outer.contains(x,y) && (exclude==null||!exclude.contains(x,y));}
        double area(){return outer.getArea()-(exclude==null?0:exclude.getArea());}
        double score(ROI source, Rule rule){
            if(rule==Rule.CENTROID || source.isPoint()){
                // QuPath stores pixel corners at integers. Match nearest pixel, including ties to even.
                double x=Math.rint(source.getCentroidX()-.5)+.5, y=Math.rint(source.getCentroidY()-.5)+.5;
                return contains(x,y)?1:0;
            }
            if(!source.isArea())return 0;
            var hit=source.getGeometry().intersection(outer.getGeometry());
            if(exclude!=null)hit=hit.difference(exclude.getGeometry());
            return hit.getArea();
        }
    }
    record Counts(int targets,int positive,int detections,int assigned) {
        double percentage(){return targets==0?Double.NaN:100.0*positive/targets;}
        Counts plus(Counts other){return new Counts(targets+other.targets,positive+other.positive,
                detections+other.detections,assigned+other.assigned);}
    }
    private static boolean matches(PathObject o,String step,String cls) {
        return hasRoi(o) && (step.isEmpty()||step.equals(o.getMetadata().get("CI Workflow step"))) && hasClass(o,cls);
    }

    // Bounding boxes only select candidates. Exact contains/intersection and tie-breaking remain unchanged.
    private static Envelope bounds(ROI roi) {
        return new Envelope(roi.getBoundsX(),roi.getBoundsX()+roi.getBoundsWidth(),
                roi.getBoundsY(),roi.getBoundsY()+roi.getBoundsHeight());
    }

    static Counts measure(PathObjectHierarchy hierarchy,Options opt,BooleanSupplier cancelled){
        var regions=new LinkedHashMap<PathObject,Integer>();
        var byPlane=new HashMap<ImagePlane,STRtree>();
        var parents=switch(opt.target()){
            case CELLS, NUCLEI, CYTOPLASM -> hierarchy.getCellObjects();
            case ANNOTATIONS -> hierarchy.getAnnotationObjects();
            case DETECTIONS -> hierarchy.getDetectionObjects();
        };
        for(var obj:parents){
            if(!matches(obj,opt.parentStep(),opt.parentClass()) || opt.target()==Target.DETECTIONS && obj.isCell())continue;
            var nucleus=obj instanceof qupath.lib.objects.PathCellObject c?c.getNucleusROI():null;
            var roi=opt.target()==Target.NUCLEI?nucleus:obj.getROI();
            if(roi==null||!roi.isArea())continue;
            var region=new Region(obj,roi,opt.target()==Target.CYTOPLASM?nucleus:null);
            regions.put(obj,0);
            byPlane.computeIfAbsent(plane(roi),k->new STRtree()).insert(bounds(roi),region);
        }
        int assigned=0,total=0,positive=0;
        var prefix=opt.prefix();
        for(var child:hierarchy.getDetectionObjects()){
            WorkflowImageSettings.check(cancelled);
            if(child.isCell() || regions.containsKey(child) || !matches(child,opt.childStep(),opt.childClass()))continue;
            total++;
            var roi=child.getROI();
            var index=byPlane.get(plane(roi));
            Region best=null;
            double score=0;
            if(index!=null){
                var envelope=bounds(roi);
                envelope.expandBy(1);
                for(var candidate:index.query(envelope)){
                    var region=(Region)candidate;
                    double match=region.score(roi,opt.rule());
                    if(match<=0)continue;
                    if(best==null || match>score || match==score && (region.area()<best.area() ||
                            region.area()==best.area() && region.object().getID().compareTo(best.object().getID())<0)){
                        best=region;score=match;
                    }
                }
            }
            var key=prefix+": Target ID";
            if(best!=null){
                assigned++;
                regions.merge(best.object(),1,Integer::sum);
                child.getMetadata().put(key,best.object().getID().toString());
            } else child.getMetadata().remove(key);
            try(var ml=child.getMeasurementList()){ml.put(prefix+": Assigned",best==null?0:1);}
            if(opt.classify()&&!opt.childLabel().isBlank())child.setPathClass(PathClass.fromString(opt.childLabel()));
        }
        for(var entry:regions.entrySet()){
            var obj=entry.getKey();
            var count=entry.getValue();
            boolean hit=count>=opt.minimum();
            if(hit)positive++;
            try(var ml=obj.getMeasurementList()){
                ml.put(prefix+": Count",count);ml.put(prefix+": Positive",hit?1:0);
            }
            if(opt.classify())obj.setPathClass(PathClass.fromString(prefix+(hit?" positive":" negative")));
        }
        return new Counts(regions.size(),positive,total,assigned);
    }
    private ObjectAssignment(){}
}
