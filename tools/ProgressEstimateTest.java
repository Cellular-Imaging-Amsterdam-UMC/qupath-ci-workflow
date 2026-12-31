package qupath.ext.ciworkflow;

import static qupath.ext.ciworkflow.Workflow.Kind.*;

/** Run with java -ea after compiling against the extension and the QuPath app. */
public class ProgressEstimateTest {
    public static void main(String[] args) {
        assert WorkflowRun.estimateRemaining(ANALYSIS, 6, 40, .5) == -1;
        assert WorkflowRun.estimateRemaining(SAVE_RESULTS, 6, 40, .5) == -1;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 6, 40, .5) == 40;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 1, 25, .6) == -1;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 6, 10, .45) == -1;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 6, 10, 1) == -1;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 100, 2, .99) == -1;
        assert WorkflowRun.estimateRemaining(SEGMENTATION, 6, 5, Double.NaN) == -1;
        System.out.println("WORKFLOW_ESTIMATES_OK");
    }
}
