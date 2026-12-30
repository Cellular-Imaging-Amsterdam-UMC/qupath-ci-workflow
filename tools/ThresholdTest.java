package qupath.ext.ciworkflow;

import com.google.gson.JsonObject;
import java.util.Arrays;

public class ThresholdTest {
    private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);}
    private static WorkflowThreshold.Settings config(WorkflowThreshold.Method method,double grow){
        return new WorkflowThreshold.Settings("Insulin",method,100,null,null,1,grow,0,0,0,0,true,"Region",false,false,false,false);
    }
    public static void main(String[] args) {
        float[] values={101,80,0, 0,100,0, 80,0,Float.NaN};
        var manual=WorkflowThreshold.label(values,3,3,1,config(WorkflowThreshold.Method.MANUAL,1),()->false);
        check(manual.components().size()==1 && manual.components().getFirst().area()==1,"strict threshold");
        var seeded=WorkflowThreshold.label(values,3,3,1,config(WorkflowThreshold.Method.MANUAL,.75),()->false);
        check(seeded.components().size()==1 && seeded.components().getFirst().area()==3,"seed growth");
        check(Arrays.equals(seeded.labels(),new float[]{1,1,0,0,1,0,0,0,0}),"no diagonal links");
        var bimodal=new float[4096];
        for(int i=0;i<4096;i++)bimodal[i]=(i>2047?42000:500)+i%128;
        for(var m:WorkflowThreshold.Method.values()){
            if(m==WorkflowThreshold.Method.MANUAL)continue;
            double t=WorkflowThreshold.threshold(bimodal,config(m,1));
            check(t>500 && t<42128,"bad cutoff "+m+" "+t);
            System.out.println(m+" "+t);
        }
        try{WorkflowThreshold.threshold(new float[]{3,3,3},config(WorkflowThreshold.Method.OTSU,1));throw new AssertionError("flat");}
        catch(IllegalArgumentException expected){}
        var input=new JsonObject();input.addProperty("channel","Insulin");input.addProperty("method","MANUAL");
        try{WorkflowThreshold.validateRunSettings(input);throw new AssertionError("missing manual threshold");}catch(IllegalArgumentException expected){}
        input.addProperty("threshold",3);input.addProperty("minimumArea",4);
        var filtered=WorkflowThreshold.label(new float[]{10,0,9,0,0,9,0,0,0},3,3,2,WorkflowThreshold.settings(input),()->false);
        check(filtered.components().size()==1 && filtered.components().getFirst().area()==2,"calibrated area");
        System.out.println("THRESHOLD_TESTS_OK");
    }
}
