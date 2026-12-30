package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import ij.plugin.filter.RankFilters;
import ij.process.AutoThresholder;
import ij.process.ByteProcessor;
import javafx.beans.binding.Bindings;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Window;
import qupath.lib.analysis.images.ContourTracing;
import qupath.lib.analysis.images.SimpleImages;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.RoiTools;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowObjectSettings.*;

/** Single-channel intensity threshold followed by binary morphology and component tracing. */
public final class WorkflowThreshold {
    private WorkflowThreshold() {}

    enum Method {
        MANUAL("Manual"), OTSU("Otsu"), TRIANGLE("Triangle"), LI("Li"),
        YEN("Yen"), MAX_ENTROPY("MaxEntropy"), ISODATA("IsoData"), MEAN("Mean");
        final String label;
        Method(String label){this.label=label;}
        @Override public String toString(){return label;}
    }

    record Settings(String channel, Method method, double threshold, Double histogramMin,
                    Double minimumThreshold, double downsample, double growFraction, double closeRadius,
                    double openRadius, double minimumArea, double minimumSeedArea, boolean fillHoles,
                    String className, boolean replacePrevious, boolean stopIfEmpty, boolean storeOutline, boolean exclusiveRegions) {
        Settings {
            if (channel.isBlank() || className.isBlank()) throw new IllegalArgumentException("Enter a channel and output class.");
            if (downsample<1 || downsample>256) throw new IllegalArgumentException("Downsample must be between 1 and 256.");
            if (growFraction<=0 || growFraction>1) throw new IllegalArgumentException("Growth fraction must be above 0 and at most 1.");
            if (closeRadius<0 || openRadius<0 || closeRadius>100 || openRadius>100)
                throw new IllegalArgumentException("Mask radii must be between 0 and 100 analysis pixels.");
            if (minimumArea<0 || minimumSeedArea<0) throw new IllegalArgumentException("Minimum areas cannot be negative.");
        }
    }

    private static double value(JsonObject cfg,String key,double fallback){
        var v=number(cfg,key);
        return v==null?fallback:v;
    }

    static Settings settings(JsonObject cfg) {
        var method=choice(cfg,"method",Method.OTSU);
        if (method==Method.MANUAL && number(cfg,"threshold")==null)
            throw new IllegalArgumentException("Enter the raw intensity threshold.");
        return new Settings(text(cfg,"channel",""),method,value(cfg,"threshold",0),number(cfg,"histogramMin"),
                number(cfg,"minimumThreshold"),value(cfg,"downsample",1),value(cfg,"growFraction",1),
                value(cfg,"closeRadius",0),value(cfg,"openRadius",0),value(cfg,"minimumArea",0),
                value(cfg,"minimumSeedArea",0),flag(cfg,"fillHoles",false),text(cfg,"className","Threshold region"),
                flag(cfg,"replacePrevious",false),flag(cfg,"stopIfEmpty",false),flag(cfg,"storeOutline",false),flag(cfg,"exclusiveRegions",false));
    }

    public static void validateRunSettings(JsonObject cfg){settings(cfg);}

    private static TextField numeric(JsonObject cfg,String name,String fallback){
        var field=new TextField(cfg.has(name) && !cfg.get(name).isJsonNull()?cfg.get(name).getAsString():fallback);
        field.setId("threshold-"+name);
        return field;
    }
    private static void readNumber(JsonObject cfg,TextField field){
        String key=field.getId().substring("threshold-".length());
        String s=field.getText().strip();
        if(s.isEmpty() && (key.equals("histogramMin")||key.equals("minimumThreshold")))return;
        try {
            double v=Double.parseDouble(s);
            if(Double.isFinite(v)){cfg.addProperty(key,v);return;}
        }catch(NumberFormatException ignored){}
        throw new IllegalArgumentException("Enter a finite number for "+key+".");
    }
    private static CheckBox tick(JsonObject cfg,String key,String title){
        var box=new CheckBox(title);
        box.setId("threshold-"+key);box.setSelected(flag(cfg,key,false));
        return box;
    }
    private static void row(GridPane grid,int index,String label,Control input){
        var name=new Label(label);name.setLabelFor(input);
        input.setMaxWidth(Double.MAX_VALUE);
        grid.addRow(index,name,input);
        GridPane.setHgrow(input,Priority.ALWAYS);
    }

    public static JsonObject configure(QuPathGUI gui,Window owner,ImageData<BufferedImage> sample,JsonObject cfg){
        var dialog=CiUi.<JsonObject>dialog();
        dialog.initOwner(owner);
        dialog.setTitle("Single Channel Threshold · Workflow settings");
        CiUi.stepHeader(dialog,"Single Channel Threshold");
        dialog.setResizable(true);
        var channel=new ComboBox<String>();
        channel.setId("threshold-channel");channel.setEditable(true);
        if(sample!=null)channel.getItems().addAll(sample.getServer().getMetadata().getChannels().stream().map(ImageChannel::getName).toList());
        channel.setValue(text(cfg,"channel",channel.getItems().isEmpty()?"":channel.getItems().getFirst()));
        channel.getEditor().setText(channel.getValue());
        var method=combo(Method.values(),choice(cfg,"method",Method.OTSU));
        method.setId("threshold-method");
        var manual=method.valueProperty().isEqualTo(Method.MANUAL);
        var cutoff=numeric(cfg,"threshold","0");
        var lower=numeric(cfg,"histogramMin","");
        var floor=numeric(cfg,"minimumThreshold","");
        lower.setPromptText("All finite pixels");floor.setPromptText("No lower limit");
        cutoff.disableProperty().bind(manual.not());
        lower.disableProperty().bind(manual);floor.disableProperty().bind(manual);
        var scale=numeric(cfg,"downsample","1");
        var factor=numeric(cfg,"growFraction","1");
        var close=numeric(cfg,"closeRadius","0");
        var open=numeric(cfg,"openRadius","0");
        var min=numeric(cfg,"minimumArea","0");
        var core=numeric(cfg,"minimumSeedArea","0");
        factor.setTooltip(new Tooltip("Grow from pixels above the cutoff into connected pixels above this fraction of the cutoff (0 to 1)."));
        core.setTooltip(new Tooltip("Required area of pixels above the main threshold, before accepting a region."));
        scale.setTooltip(new Tooltip("1 uses full resolution. 4 samples the image four times more coarsely along each axis."));
        lower.setTooltip(new Tooltip("Ignore raw values below this limit when computing the automatic threshold."));
        floor.setTooltip(new Tooltip("Do not use an automatic cutoff below this intensity."));
        var name=new TextField(text(cfg,"className","Threshold region"));
        name.setId("threshold-className");
        var unit=sample==null?"µm² or px²":sample.getServer().getPixelCalibration().hasPixelSizeMicrons()?"µm²":"px²";
        var grid=new GridPane();grid.setVgap(7);grid.setHgap(16);
        row(grid,0,"Channel",channel);row(grid,1,"Method",method);
        row(grid,2,"Manual threshold",cutoff);row(grid,3,"Histogram minimum",lower);
        row(grid,4,"Minimum auto threshold",floor);row(grid,5,"Downsample",scale);
        row(grid,6,"Growth fraction",factor);row(grid,7,"Closing radius (analysis px)",close);
        row(grid,8,"Opening radius (analysis px)",open);row(grid,9,"Minimum region ("+unit+")",min);
        row(grid,10,"Minimum seed area ("+unit+")",core);row(grid,11,"Annotation class",name);
        var note=new Label();note.setWrapText(true);
        note.textProperty().bind(Bindings.when(manual).then("Mark pixels above the raw value. A growth fraction below 1 includes weaker connected pixels.")
                .otherwise("Calculate the threshold for each image. Mark brighter pixels and optionally grow into weaker connected pixels. Use 1 for no growth."));
        var fill=tick(cfg,"fillHoles","Fill holes in each annotation");
        var replace=tick(cfg,"replacePrevious","Replace earlier annotations from this workflow step");
        var stop=tick(cfg,"stopIfEmpty","Stop if no regions are found");
        var outline=tick(cfg,"storeOutline","Include outlines in the measurement export");
        var exclusive=tick(cfg,"exclusiveRegions","Stop if other area annotations are present");
        var error=new Label();error.setWrapText(true);
        var form=new VBox(9,note,grid,fill,replace,stop,exclusive,outline);
        form.setPadding(new Insets(4,12,2,4));
        var scroll=new ScrollPane(form);scroll.setFitToWidth(true);
        scroll.setPrefViewportWidth(496);
        scroll.setPrefViewportHeight(Math.min(605,javafx.stage.Screen.getPrimary().getVisualBounds().getHeight()*.68));
        var pane=dialog.getDialogPane();pane.setContent(new VBox(5,scroll,error));
        var save=new ButtonType("Save step",ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,save);
        pane.lookupButton(save).addEventFilter(ActionEvent.ACTION,e->{
            try{
                var result=new JsonObject();
                result.addProperty("channel",channel.getEditor().getText().strip());
                result.addProperty("method",method.getValue().name());
                result.addProperty("className",name.getText().strip());
                for(var field:List.of(cutoff,lower,floor,scale,factor,close,open,min,core))
                    if(!field.isDisabled())readNumber(result,field);
                for(var box:List.of(fill,replace,stop,exclusive,outline))result.addProperty(box.getId().substring(10),box.isSelected());
                validateRunSettings(result);
                pane.setUserData(result);
            }catch(IllegalArgumentException ex){error.setText(ex.getMessage());e.consume();}
        });
        dialog.setResultConverter(type->type==save?(JsonObject)pane.getUserData():null);
        return dialog.showAndWait().orElse(null);
    }

    static double threshold(float[] pixels,Settings s) {
        if(s.method()==Method.MANUAL)return s.threshold();
        double min=Double.POSITIVE_INFINITY,max=Double.NEGATIVE_INFINITY;
        double lower=s.histogramMin()==null?Double.NEGATIVE_INFINITY:s.histogramMin();
        for(float v:pixels)if(Float.isFinite(v)&&v>=lower){min=Math.min(min,v);max=Math.max(max,v);}
        if(!(min<max))throw new IllegalArgumentException("The selected channel has no intensity range above the histogram minimum.");
        double scale=255/(max-min);
        int[] counts=new int[256];
        for(float v:pixels)if(Float.isFinite(v)&&v>=lower)counts[(int)Math.round((v-min)*scale)]++;
        int bin=new AutoThresholder().getThreshold(s.method().label,counts);
        if(bin<0 || bin>255)throw new IllegalArgumentException("No valid threshold. Try another method or a manual value.");
        double t=min+(bin+.5)/scale;
        return s.minimumThreshold()==null?t:Math.max(t,s.minimumThreshold());
    }

    record Support(int area,int bright,int seed){}
    record Mask(float[] labels, List<Support> components, double cutoff,double growth){}
    static Mask label(float[] pixels,int w,int h,double pixelArea,Settings s,BooleanSupplier cancelled){
        double cutoff=threshold(pixels,s);
        if(s.growFraction()<1 && cutoff<=0)throw new IllegalArgumentException("Use growth fraction 1 for a nonpositive threshold.");
        double growth=cutoff*s.growFraction();
        int n=pixels.length;
        byte[] binary=new byte[n];
        for(int i=0;i<n;i++)if(Float.isFinite(pixels[i]) && pixels[i]>growth)binary[i]=(byte)255;
        var bp=new ByteProcessor(w,h,binary);
        var rank=new RankFilters();
        if(s.closeRadius()>0){
            rank.rank(bp,s.closeRadius(),RankFilters.MAX);
            rank.rank(bp,s.closeRadius(),RankFilters.MIN);
        }
        WorkflowImageSettings.check(cancelled);
        if(s.openRadius()>0){
            rank.rank(bp,s.openRadius(),RankFilters.MIN);
            rank.rank(bp,s.openRadius(),RankFilters.MAX);
        }
        byte[] mask=(byte[])bp.getPixels();
        int[] queue=new int[n];
        float[] labels=new float[n];
        var components=new ArrayList<Support>();
        for(int k=0;k<n;k++){
            if(k%w==0)WorkflowImageSettings.check(cancelled);
            if(mask[k]==0)continue;
            int head=0,count=1,bright=0,seed=0;
            mask[k]=0;queue[0]=k;
            while(head<count){
                int pos=queue[head++];
                if((head&65535)==0)WorkflowImageSettings.check(cancelled);
                float v=pixels[pos];
                if(Float.isFinite(v)){
                    if(v>growth)bright++;
                    if(v>cutoff)seed++;
                }
                if(pos%w>0 && mask[pos-1]!=0){mask[pos-1]=0;queue[count++]=pos-1;}
                if(pos%w<w-1 && mask[pos+1]!=0){mask[pos+1]=0;queue[count++]=pos+1;}
                if(pos>=w && mask[pos-w]!=0){mask[pos-w]=0;queue[count++]=pos-w;}
                if(pos<n-w && mask[pos+w]!=0){mask[pos+w]=0;queue[count++]=pos+w;}
            }
            if(seed==0 || count*pixelArea<s.minimumArea() || seed*pixelArea<s.minimumSeedArea())continue;
            if(components.size()>=100000)throw new IllegalArgumentException("Too many regions. Increase the minimum area or threshold.");
            components.add(new Support(count,bright,seed));
            for(int j=0;j<count;j++)labels[queue[j]]=components.size();
        }
        return new Mask(labels,components,cutoff,growth);
    }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries,JsonObject cfg,Path folder,
            BooleanSupplier cancelled,BiConsumer<Double,String> progress)throws Exception{
        var s=settings(cfg);
        var step=folder.getFileName().toString();
        var runs=folder.getParent().getParent();
        var owner=runs!=null && runs.endsWith("runs") && runs.getParent()!=null?runs.getParent().getFileName().toString():null;
        if(s.replacePrevious() && owner==null)throw new IllegalArgumentException("Replacement requires a workflow run directory.");
        return WorkflowImageObjects.process(gui,project,entries,folder.resolve("threshold.json"),
                "classifying channel "+s.channel(),cancelled,progress,data->{
            var server=data.getServer();
            var names=server.getMetadata().getChannels().stream().map(ImageChannel::getName).toList();
            int channel=names.indexOf(s.channel());
            if(channel<0 || channel!=names.lastIndexOf(s.channel()))throw new IllegalArgumentException("Choose a unique channel name: "+s.channel());
            if(server.nZSlices()!=1 || server.nTimepoints()!=1)
                throw new IllegalArgumentException("Single Channel Threshold requires a 2D image. Prepare a projection or a single time point first.");
            double ds=s.downsample();
            var hierarchy=data.getHierarchy();
            var previous=s.replacePrevious()?hierarchy.getAnnotationObjects().stream().filter(o->
                    step.equals(o.getMetadata().get("CI Workflow step")) && owner.equals(o.getMetadata().get("CI Workflow name"))).toList():List.<PathObject>of();
            if(s.exclusiveRegions()){
                var owned=new HashSet<>(previous);
                if(hierarchy.getAnnotationObjects().stream().anyMatch(a->a.hasROI() && a.getROI().isArea() && !owned.contains(a)))
                    throw new IllegalArgumentException("Unrelated area annotations would also be used for segmentation. Choose a separate project entry.");
            }
            var cal=server.getPixelCalibration();
            double area=cal.hasPixelSizeMicrons()?cal.getPixelWidthMicrons()*cal.getPixelHeightMicrons():1;
            double pixels=Math.ceil(server.getWidth()/ds)*Math.ceil(server.getHeight()/ds);
            if(pixels<1 || pixels>Math.min(120_000_000,Runtime.getRuntime().maxMemory()*.42/(32+4*server.nChannels())))
                throw new IllegalArgumentException("Increase downsample for this image to fit the threshold mask in memory.");
            var req=RegionRequest.createInstance(server.getPath(),ds,0,0,server.getWidth(),server.getHeight(),0,0);
            var image=server.readRegion(req);
            var w=image.getWidth();var h=image.getHeight();
            var mask=label(image.getRaster().getSamples(0,0,w,h,channel,(float[])null),w,h,area*ds*ds,s,cancelled);
            int count=mask.components().size();
            var objects=new ArrayList<PathObject>();
            if(count>0){
                var rois=ContourTracing.createROIs(SimpleImages.createFloatImage(mask.labels(),w,h),req,1,-1);
                if(rois.size()!=count)throw new IllegalStateException("Threshold component and outline counts differ.");
                for(var item:rois.entrySet()){
                    WorkflowImageSettings.check(cancelled);
                    int label=item.getKey().intValue();
                    var roi=s.fillHoles()?RoiTools.fillHoles(item.getValue()):item.getValue();
                    var obj=PathObjects.createAnnotationObject(roi,PathClass.fromString(s.className()));
                    var support=mask.components().get(label-1);
                    obj.getMetadata().put("CI Workflow step",step);
                    if(owner!=null)obj.getMetadata().put("CI Workflow name",owner);
                    if(s.storeOutline()){
                        var points=new StringJoiner(";");
                        for(var p:roi.getAllPoints())points.add(p.getX()+","+p.getY());
                        obj.getMetadata().put("Threshold outline px",points.toString());
                    }
                    try(var ml=obj.getMeasurementList()){
                        ml.put("Threshold cutoff",mask.cutoff());
                        ml.put("Threshold growth cutoff",mask.growth());
                        ml.put("Threshold seed (%)",100.0*support.seed()/support.area());
                        ml.put("Threshold support (%)",100.0*support.bright()/support.area());
                        ml.put("Native pixels",roi.getArea());
                    }
                    objects.add(obj);
                }
            }
            if(objects.isEmpty() && s.stopIfEmpty())throw new IllegalArgumentException("No regions found. Check the channel and threshold before downstream segmentation.");
            objects.sort(Comparator.comparingDouble((PathObject o)->o.getROI().getCentroidY()).thenComparingDouble(o->o.getROI().getCentroidX()));
            for(int i=0;i<objects.size();i++)objects.get(i).setName(String.format(Locale.ROOT,"%s %03d",s.className(),i+1));
            WorkflowImageSettings.check(cancelled);
            if(!previous.isEmpty())hierarchy.removeObjects(previous,true);
            if(!objects.isEmpty())hierarchy.addObjects(objects);
            return new WorkflowImageObjects.Processed(!objects.isEmpty()||!previous.isEmpty(),Map.of(
                    "channel",s.channel(),"method",s.method().name(),"cutoff",mask.cutoff(),"growthCutoff",mask.growth(),
                    "downsample",ds,"regions",objects.size(),"replaced",previous.size(),"areaUnit",cal.hasPixelSizeMicrons()?"µm²":"px²"));
        });
    }
}
