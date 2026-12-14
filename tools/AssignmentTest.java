package qupath.ext.ciworkflow;

import qupath.lib.objects.PathObject;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.roi.ROIs;
import qupath.lib.regions.ImagePlane;
import com.google.gson.JsonParser;
import java.util.List;

/** Run with the QuPath app and workflow JAR on the classpath. */
public class AssignmentTest {
    private static PathObject spot(double x,double y,double width,int z){
        var spot=PathObjects.createDetectionObject(ROIs.createRectangleROI(x,y,width,2,ImagePlane.getPlane(z,0)));
        spot.getMetadata().put("CI Workflow step","spots");
        return spot;
    }
    private static ObjectAssignment.Options options(String mode,String target,int min) {
        return new ObjectAssignment.Options(true,ObjectAssignment.Target.valueOf(target),
                ObjectAssignment.Rule.valueOf(mode),"spots","cells","","","Foci",min,false,"");
    }
    public static void main(String[] args) {
        var plane=ImagePlane.getPlane(0,0);
        var cells=new PathObjectHierarchy();
        var left=PathObjects.createCellObject(ROIs.createRectangleROI(0,0,20,20,plane),
                ROIs.createRectangleROI(4,4,8,8,plane),null,null);
        var right=PathObjects.createCellObject(ROIs.createRectangleROI(20,0,10,20,plane),null,null,null);
        for(var c:List.of(left,right))c.getMetadata().put("CI Workflow step","cells");
        var first=spot(5,5,2,0);
        var second=spot(15,1,1,0);
        var straddle=spot(19,5,6,0);
        var outside=spot(28,5,10,0);
        var otherZ=spot(5,5,2,1);
        cells.addObjects(List.of(left,right,first,second,straddle,outside,otherZ));
        var centres=ObjectAssignment.measure(cells,options("CENTROID","CELLS",2),()->false);
        if(!centres.equals(new ObjectAssignment.Counts(2,1,5,3)))throw new AssertionError(centres);
        if(!right.getID().toString().equals(straddle.getMetadata().get("Foci: Target ID")))throw new AssertionError();
        var overlap=ObjectAssignment.measure(cells,options("MAX_OVERLAP","CELLS",2),()->false);
        if(!overlap.equals(new ObjectAssignment.Counts(2,2,5,4)))throw new AssertionError(overlap);
        var nuclei=ObjectAssignment.measure(cells,options("CENTROID","NUCLEI",1),()->false);
        if(!nuclei.equals(new ObjectAssignment.Counts(1,1,5,1))||outside.getMetadata().containsKey("Foci: Target ID"))throw new AssertionError(nuclei);
        var cytoplasm=ObjectAssignment.measure(cells,options("CENTROID","CYTOPLASM",1),()->false);
        if(cytoplasm.assigned()!=2)throw new AssertionError(cytoplasm);
        if(Double.isFinite(ObjectAssignment.measure(new PathObjectHierarchy(),options("CENTROID","CELLS",1),()->false).percentage()))throw new AssertionError();
        if(ObjectAssignment.read(JsonParser.parseString("{}").getAsJsonObject()).enabled())throw new AssertionError();
        System.out.println("ASSIGNMENT_OK");
    }
}
