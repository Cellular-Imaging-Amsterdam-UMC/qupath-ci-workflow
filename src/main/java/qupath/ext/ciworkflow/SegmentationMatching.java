package qupath.ext.ciworkflow;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;

import static qupath.ext.ciworkflow.WorkflowCompareSegmentations.Instance;

/** Sparse maximum-cardinality matching. Among equally large matches maximize total IoU. */
final class SegmentationMatching {
    record Pair(int a,int b,double iou) {}

    static final class Result {
        final Pair[] left, right;
        final int[] parts, parents;
        Result(int a,int b) {
            left=new Pair[a];right=new Pair[b];
            parts=new int[a];parents=new int[b];
        }
        int count(){int n=0; for(var pair:left)if(pair!=null)n++;return n;}
        double meanIoU() {
            int n=0;double sum=0;
            for(var p:left)if(p!=null){n++;sum+=p.iou;}
            return n>0?sum/n:Double.NaN;
        }
        int splits(){return (int)Arrays.stream(parts).filter(k->k>=2).count();}
        int merges(){return (int)Arrays.stream(parents).filter(k->k>=2).count();}
    }

    /** Overlap of at least half the smaller area counts as a possible split or merge fragment. */
    static Result compare(List<Instance> a,List<Instance> b,double threshold,BooleanSupplier cancelled) {
        var index=new STRtree();
        for(int i=0;i<b.size();i++)index.insert(b.get(i).area().getEnvelopeInternal(),i);
        var result=new Result(a.size(),b.size());
        var graph=new SegmentationMatching(result);
        for(int i=0;i<a.size();i++){
            WorkflowImageSettings.check(cancelled);
            var first=a.get(i);
            Geometry region=first.area();
            double areaA=region.getArea();
            var candidates=index.query(region.getEnvelopeInternal());
            for(var candidate:candidates){
                int j=(Integer)candidate;
                var second=b.get(j);
                if(first.z()!=second.z()||first.t()!=second.t())continue;
                Geometry other=second.area();
                double intersection=region.equalsExact(other)? areaA:
                        OverlayNGRobust.overlay(region,other,OverlayNG.INTERSECTION).getArea();
                if(intersection<=0)continue;
                double areaB=other.getArea();
                if(intersection>=0.5*Math.min(areaA,areaB)){
                    result.parts[i]++;
                    result.parents[j]++;
                }
                double iou=Math.min(1,intersection/(areaA+areaB-intersection));
                if(iou>=threshold)graph.add(new Pair(i,j,iou));
            }
        }
        graph.solve(cancelled);
        return result;
    }

    private final Result result;
    private final int na;
    private final List<List<Pair>> edges;
    private final double[] distances;
    private final boolean[] queued;
    private final Pair[] previous;

    SegmentationMatching(Result result) {
        this.result=result;
        na=result.left.length;
        int n=na+result.right.length;
        edges=new ArrayList<>(n);
        for(int i=0;i<n;i++)edges.add(new ArrayList<>());
        distances=new double[n];
        queued=new boolean[n];
        previous=new Pair[n];
    }

    void add(Pair edge){
        edges.get(edge.a).add(edge);
        edges.get(na+edge.b).add(edge);
    }

    void solve(BooleanSupplier cancelled) {
        // Most pairs are isolated. Solve contested components independently to avoid a dense N x M matrix.
        var seen=new boolean[edges.size()];
        var component=new ArrayList<Integer>();
        for(int a=0;a<na;a++){
            if(seen[a]||edges.get(a).isEmpty())continue;
            WorkflowImageSettings.check(cancelled);
            var first=edges.get(a).getFirst();
            if(edges.get(a).size()==1 && edges.get(na+first.b).size()==1){
                result.left[a]=result.right[first.b]=first;
                continue;
            }
            component.clear();
            component.add(a);seen[a]=true;
            for(int i=0;i<component.size();i++){
                int k=component.get(i);
                edges.get(k).sort(Comparator.comparingDouble(Pair::iou).reversed().thenComparingInt(Pair::a).thenComparingInt(Pair::b));
                for(var edge:edges.get(k)){
                    int next=k<na?na+edge.b:edge.a;
                    if(!seen[next]){component.add(next);seen[next]=true;}
                }
            }
            while(augment(component,cancelled))WorkflowImageSettings.check(cancelled);
        }
    }

    private boolean augment(List<Integer> component,BooleanSupplier cancelled) {
        // Forward edges cost 1-IoU, reverse matched edges negate that cost.
        var queue=new ArrayDeque<Integer>();
        for(int k:component){
            distances[k]=Double.POSITIVE_INFINITY;
            previous[k]=null;
            if(k<na && result.left[k]==null){
                distances[k]=0;queue.add(k);queued[k]=true;
            }
        }
        while(!queue.isEmpty()){
            WorkflowImageSettings.check(cancelled);
            int k=queue.remove();
            queued[k]=false;
            for(var p:edges.get(k)){
                boolean forward=k<na;
                if(forward==(result.left[p.a]==p))continue;
                int next=forward?na+p.b:p.a;
                double distance=distances[k]+(forward?1-p.iou:p.iou-1);
                if(distance+1e-12>=distances[next])continue;
                distances[next]=distance;previous[next]=p;
                if(!queued[next]){queue.add(next);queued[next]=true;}
            }
        }
        int best=-1;
        for(int k:component)
            if(k>=na && previous[k]!=null && result.right[k-na]==null && (best<0||distances[k]<distances[best]))best=k;
        if(best<0)return false;
        for(var edge=previous[best];edge!=null;){
            var reverse=previous[edge.a];
            result.left[edge.a]=edge;result.right[edge.b]=edge;
            edge=reverse==null?null:previous[na+reverse.b];
        }
        return true;
    }
}
