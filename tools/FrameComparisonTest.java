package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerMetadata;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.regions.ImagePlane;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.ROIs;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

import static qupath.ext.ciworkflow.WorkflowCompareSegmentations.Instance;

/** Compile against the built workflow and QuPath app JARs. No user project or network is needed. */
public final class FrameComparisonTest {
    private static void require(boolean valid,String message){if(!valid)throw new AssertionError(message);}
    private static void near(double got,double wanted){require(Math.abs(got-wanted)<.00001,"Expected "+wanted+" but found "+got);}
    private static JsonObject json(String value){return JsonParser.parseString(value).getAsJsonObject();}
    private static void invalid(Runnable job){
        try{job.run();throw new AssertionError("Invalid input accepted");}catch(IllegalArgumentException expected){}
    }

    /** The last two columns lie in the second tile. Two time points, two Z slices. */
    private static final class Stack extends WrappedBufferedImageServer {
        private final ImageServerMetadata info;
        private int reads;
        Stack(){
            super("Stack",new BufferedImage(514,4,BufferedImage.TYPE_USHORT_GRAY));
            info=new ImageServerMetadata.Builder(super.getOriginalMetadata())
                    .sizeT(2).sizeZ(2).timepoints(TimeUnit.SECONDS,100,130)
                    .pixelSizeMicrons(.5,.75).zSpacingMicrons(2).build();
        }
        @Override public ImageServerMetadata getOriginalMetadata(){return info==null?super.getOriginalMetadata():info;}
        @Override public ImageServerMetadata getMetadata(){return getOriginalMetadata();}
        @Override public BufferedImage readRegion(RegionRequest req){
            reads++;
            require(req.getWidth()<=512 && req.getHeight()<=512 && req.getDownsample()==1,"Unbounded request");
            var buffer=new BufferedImage(req.getWidth(),req.getHeight(),BufferedImage.TYPE_USHORT_GRAY);
            for (int y=0;y<req.getHeight();y++)for(int x=0;x<req.getWidth();x++)
                buffer.getRaster().setSample(x,y,0,req.getT()*100+req.getZ()*10+(x+req.getX()>=512?2:0));
            return buffer;
        }
    }

    private static List<PathObject> frames(ImageData<BufferedImage> image,JsonObject config)throws Exception{
        return WorkflowMeasureFrames.measure(image,WorkflowMeasureFrames.settings(config),()->false,(f,s)->{});
    }

    private static void measure()throws Exception{
        var config=json("{\"thresholds\":[10],\"names\":[\"Cy3\"]}");
        try(var server=new Stack()){
            var input=new ImageData<BufferedImage>(server);
            var rows=frames(input,config);
            require(rows.size()==2 && server.reads==8,"Expected two time points across two tiles");
            var series=AnimationInsights.measurements(rows, new Workflow.Step("frame", Workflow.Kind.MEASURE_FRAMES,0,0,config,false));
            var signal=series.stream().filter(s->s.name().equals("Cy3 peak")).findFirst().orElseThrow().values();
            require(signal.size()==2 && signal.getLast().label().equals("2"),"Replay lost frame numbers");
            near(signal.getFirst().value(),12);
            near(signal.getLast().value(),112);
            var first=rows.getFirst().getMeasurementList();
            near(first.get("Cy3 peak"),12);
            near(first.get("Cy3 mean"),5+4./514);
            near(first.get("Cy3 finite samples"),514*4*2);
            near(first.get("Cy3 above threshold percent"),100./514);
            near(first.get("Cy3 centroid X um"),513*.5);
            near(first.get("Cy3 centroid Y um"),2*.75);
            near(first.get("Cy3 signal volume um3"),8*.5*.75*2);
            var second=rows.getLast();
            near(second.getMeasurementList().get("Time (min)"),.5);
            near(second.getMeasurementList().get("Cy3 peak"),112);
            require(second.getROI().getT()==1 && second.getROI().getZ()==0,"Timepoint plane lost");
            config.addProperty("zMode","MAX");
            config.add("times",JsonParser.parseString("[2,3.5]"));
            config.addProperty("timeUnit","h");
            rows=frames(input,config);
            require(input.getHierarchy().getAnnotationObjects().size()==2,"Duplicate frame annotations");
            near(rows.getFirst().getMeasurementList().get("Cy3 mean"),10+4./514);
            near(rows.getLast().getMeasurementList().get("Time (h)"),3.5);
            require(!rows.getFirst().getMeasurementList().containsKey("Cy3 signal volume um3"),"Projection reported volume");
            config.addProperty("zMode","FIRST");
            config.addProperty("useAnnotations",true);
            var roi=PathObjects.createAnnotationObject(ROIs.createRectangleROI(510,1,4,2,ImagePlane.getDefaultPlane()));
            input.getHierarchy().addObject(roi);
            rows=frames(input,config);
            near(rows.getFirst().getMeasurementList().get("Cy3 mean"),1);
            near(rows.getFirst().getMeasurementList().get("Cy3 finite samples"),8);
            near(rows.getFirst().getMeasurementList().get("Cy3 above threshold percent"),0);
            require(!rows.getFirst().getMeasurementList().containsKey("Cy3 centroid Y um"),"Centroid on empty mask");
            require(input.getHierarchy().getAnnotationObjects().contains(roi),"Original annotation lost");
            try{
                WorkflowMeasureFrames.measure(input,WorkflowMeasureFrames.settings(config),()->true,(f,s)->{});
                throw new AssertionError("Cancellation ignored");
            }catch(CancellationException expected){}
            require(input.getHierarchy().getAnnotationObjects().size()==3,"Cancellation damaged the hierarchy");
            invalid(()->WorkflowMeasureFrames.validate(json("{\"times\":[0,1,1]}")));
            invalid(()->WorkflowMeasureFrames.validate(json("{\"thresholds\":[true]}")));
            invalid(()->WorkflowMeasureFrames.validate(json("{\"names\":[\"X\",\"X\"]}")));
            invalid(()->WorkflowMeasureFrames.settings(json("{\"times\":[5]}")).checkImage(server));
        }
        System.out.println("MEASURE_FRAMES_OK");
    }

    private static Instance rect(double x,double width,int frame) {
        return new Instance(UUID.randomUUID(),0,frame,new GeometryFactory().toGeometry(new Envelope(x,x+width,0,10)));
    }

    private static void geometry() throws Exception {
        var single=List.of(rect(0,20,0));
        var split=List.of(rect(0,10,0),rect(10,10,0));
        var scores=SegmentationMatching.compare(single,split,.5,()->false);
        require(scores.count()==1 && scores.splits()==1 && scores.merges()==0,"Incorrect split");
        near(scores.meanIoU(),.5);
        var merged=SegmentationMatching.compare(split,single,.5,()->false);
        require(merged.count()==1 && merged.splits()==0 && merged.merges()==1,"Incorrect merge");
        var same=SegmentationMatching.compare(split,split,.95,()->false);
        require(same.count()==2,"Incorrect self match");
        near(same.meanIoU(),1);
        require(SegmentationMatching.compare(single,List.of(rect(0,20,1)),.5,()->false).count()==0,"Matched across time");
        require(SegmentationMatching.compare(single,List.of(),.5,()->false).count()==0,"Empty match");
        var opts=WorkflowCompareSegmentations.settings(json("{\"tileSize\":10,\"edgeWidth\":1}"));
        require(SegmentationReport.edge(rect(9,2,0).area(),20,20,opts),"Interior seam missed");
        require(!SegmentationReport.edge(rect(19,1,0).area(),20,20,opts),"Image edge is not a seam");
        invalid(()->WorkflowCompareSegmentations.validate(json("{\"iou\":0}")));
        invalid(()->WorkflowCompareSegmentations.validate(json("{\"tileSize\":8,\"edgeWidth\":5}")));
        var plane=ImagePlane.getPlane(2,3);
        var cell=PathObjects.createCellObject(ROIs.createRectangleROI(0,0,10,10,plane),ROIs.createRectangleROI(1,1,5,5,plane));
        var binary=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(binary)){WorkflowCompareSegmentations.write(out,"entry",List.of(cell),()->false);}
        for(boolean nuclei:new boolean[]{true,false}){
            try(var in=new DataInputStream(new ByteArrayInputStream(binary.toByteArray()))){
                var record=WorkflowCompareSegmentations.read(in,"entry",nuclei,()->false).getFirst();
                require(record.id().equals(cell.getID()) && record.z()==2 && record.t()==3,"Lost plane or ID");
                near(record.area().getArea(),nuclei?25:100);
            }
        }
        System.out.println("SEGMENTATION_GEOMETRY_OK");
    }

    // Exhaustively enumerate small assignments independently of the optimizer.
    private static double optimal(double[][] values,int row,int taken){
        if(row==values.length)return 0;
        double result=optimal(values,row+1,taken);
        for(int j=0;j<values[row].length;j++)
            if((taken&(1<<j))==0 && values[row][j]>0)
                result=Math.max(result,10+values[row][j]+optimal(values,row+1,taken|(1<<j)));
        return result;
    }
    private static void assignments(){
        var rng=new Random(416);
        for(int trial=0;trial<500;trial++){
            int n=1+rng.nextInt(6),m=1+rng.nextInt(6);
            var graph=new double[n][m];
            var result=new SegmentationMatching.Result(n,m);
            var matching=new SegmentationMatching(result);
            for(int i=0;i<n;i++)for(int j=0;j<m;j++)if(rng.nextBoolean()){
                graph[i][j]=(1+rng.nextInt(10))/10.;
                matching.add(new SegmentationMatching.Pair(i,j,graph[i][j]));
            }
            matching.solve(()->false);
            double actual=0;
            for(var p:result.left)if(p!=null){
                require(p==result.right[p.b()],"Pair duplicated");
                actual+=10+p.iou();
            }
            near(actual,optimal(graph,0,0));
        }
        System.out.println("SEGMENTATION_MATCHING_OK 500");
    }
    public static void main(String[] args) throws Exception {measure();geometry();assignments();}
}
