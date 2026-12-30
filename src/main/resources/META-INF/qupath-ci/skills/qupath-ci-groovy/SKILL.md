---
name: qupath-ci-groovy
description: Run a native QuPath Groovy script as an intermediate CI Workflow step.
---

# QuPath Script

Use kind `GROOVY` with `settings.scriptName` (a descriptive filename ending in
`.groovy`) and `settings.script` (the complete inline Groovy source in UTF-8,
up to 512 KiB). The editor can import a local script into the graph.

Connect Data once from each required upstream branch. Use matching
`IMAGES`, `OBJECTS` or `MEASUREMENTS` links in workflow JSON and MCP.
Preserve existing typed links when they share one visible line.
The step runs once on each distinct routed project image. It uses that
image's stored image data and object hierarchy. It forwards those same
project entries through one Data output after saving each successful image.
All three typed outputs remain available in the graph.
Use `OBJECTS` or `MEASUREMENTS` to feed updated classes or measurements
into CI Analysis.

Use the native QuPath `QP` scripting functions, including
`getCurrentImageData()`, `getCurrentImageName()`, `getProject()`,
`getDetectionObjects()` and `getAnnotationObjects()`. Core QuPath imports
and the static QP imports are supplied. Work with the bound image instead
of looping over the project or accessing the active viewer. Change its
objects or their measurements in memory and leave saving to the step.
If the script fails, that image is not saved by the step. Images saved
earlier in the run retain their changes. A stop request prevents further
saves once the running script returns.

For example:

```groovy
def detections = getDetectionObjects()
println "${getCurrentImageName()} has ${detections.size()} detections"
```

In the run folder, the step saves the executed source and `script.log`.
Use an Analysis step for a plot, table, or overlay and connect its
`RESULTS` output to Save Results.

Use `workflow_context`, `workflow_save`, `workflow_validate`,
`workflow_run` and `workflow_status` through the local MCP server. Confirm
the project image IDs and the intended object mutations before running a
changing workflow. Validation checks the graph and script fields. Groovy
compilation and execution occur during the run.

Use MCP to run one selected image. If several images are selected, tell
the user to start the workflow with **Run workflow** in QuPath.

## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#workflow

- GROOVY (IMAGES, OBJECTS, MEASUREMENTS → IMAGES, OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-groovy
