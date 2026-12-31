---
name: qupath-ci-workflow
description: Build, validate and run typed QuPath workflow graphs.
---

# Workflow

In CI Workflow 0.1.63, progress messages use a single status line. Hover over the line for the full text. Image and plot navigation share the fixed preview height. **Reload editor** sits beside **Open results** at the bottom right. Press **F5** for the same action.

A new run clears previous previews. Only results produced during that run populate output cards. Archived runs remain available under Runs. A failed step shows the error on its card, including the end of a script traceback. Use the elapsed time for long analyses. Batch estimates disappear when they expire. Press **F5** or choose **Reload editor** to rebuild the canvas without starting another run. The editor also attempts recovery after a page error or a missed heartbeat while focused. Recovery requires a responsive JavaFX application thread.

Use CI Analysis 0.5.19 or later for script progress. In a CI Analysis workflow step, print a line such as `print("CI_PROGRESS 35 Measuring regions", flush=True)` in Python. Use whole percentages from 0 to 100 in ascending order, followed by a short phase or item count. The editor reserves part of the step for collecting inputs, reading output and saving the archive. Scripts without markers still show these phases. Keep sensitive information out of progress messages and exception text.

Check ngff-storage.log for per-store compact output. Use tools/compact_ngff.py with a new destination and --verify to process an existing NGFF 0.4 plate or image. Keep previously registered data in place. Use --omero only for a single image with OME XML. Never assume QuPath can directly open ZIP stores.

OME-Zarr outputs from Image Preparation, CI Spectral Unmixing and Export retain available acquisition fields in OME/METADATA.ome.xml. Check channel order after selection. Use ci-deconvolve 3.1.3 for correct immersion and sample RI in deconvolved outputs. Use ci-timepoints.json for exact per-frame times when present.

For `DECONVOLVE`, read `qupath-ci-deconvolve`. Settings previews source metadata before upstream processing. Inspect metadata-report.json for the final per-image values and warnings. CI Denoise 0.4.2 preserves microscope fields in OME-Zarr. Other upstream steps can change the channel order or calibration.

For `CONFLUENCE`, read `qupath-ci-confluence`. Use Data with IMAGES or OBJECTS as appropriate. For a plate with partial label coverage, retain both typed inputs when using image and label data. The Results port supplies field and well confluence tables to CI Analysis or Save Results. Keep replicate and acquisition time in the analysis.

For Incucyte, use the saved plate ID and source plate map. Keep each field as a time series and group objects by their T coordinate. Keep calibrated acquisition times unless the user specifically requests changing them. CI DL Segmentation uses each supplied area annotation's Z and T, or every Z/T plane when no area annotations are present. CI Workflow reads exact time coordinates from `ci-timepoints.json` in OME-Zarr exports.

Use `workflow_context` to get project entry IDs and saved filenames. Read an existing graph with `workflow_read`. Graph JSON v1 has `steps` with `id`, `kind`, `x`, `y`, `settings` and optional `bypass`, and `links` with `source`, `target` and `port`. Port values are `IMAGES`, `OBJECTS`, `MEASUREMENTS` and `RESULTS`. An omitted port means `IMAGES`.

The `step_kinds` field in `workflow_context` lists the installed workflow editor's supported kinds and their ports.
Unavailable extensions are omitted from `step_kinds`. A saved graph can still contain those steps, shown as **Missing** in the editor. Validate imported graphs on the target installation and resolve missing extensions and DL models before starting a run.

The `image_group` field of each project image in `workflow_context` is the group assigned in Project images. The project stores it as `Image group`. Derived workflow images inherit the group, and measurement tables expose that text column. For INTERACTIVE_ANALYSIS, use `imageGroups` to filter by group name and `group` = `IMAGE_GROUP` or `GROUP_CLASS` to compare groups or group/class combinations.

Use `INPUT` for existing project images or `HCS_PLATE` for HCS sources. Both emit `IMAGES` and need no incoming connection. Read `qupath-ci-hcs-ome-zarr` for HCS configuration. Use one HCS Plate step for replicate plates with a shared well template, and confirm the replicate order and acquired wells. The user starts HCS runs in the QuPath GUI after reviewing the saved selection. HCS Plate skips unavailable plates, wells and fields and reports them in `hcs-input.json`. Route the readable fields onwards. Keep replicate identity when aggregating results. With label import enabled, HCS Plate also emits `OBJECTS` for native cells or available label detections, including valid empty masks. `ANALYSIS` emits `RESULTS` for a `SAVE_RESULTS` step. Wire matching ports. SEGMENTATION emits OBJECTS and MEASUREMENTS. Link multiple segmentation steps to the same Analysis measurements port to merge their rows, with the CI Workflow step column identifying their source. Route image processing from the preceding image output. CALIBRATION writes positive X/Y pixel sizes (µm), optional Z spacing (µm), and optional frameSeconds to the entries. Prefer denoising, deconvolution and unmixing before creating objects. Use `ci_read_skill` for the available step contracts.

- IMAGE_CHECK uses calibration, channels (exact names), saturation, maxPercent, optional ceiling, quickSample (default false for all tiles on every plane), and onFailure (CONTINUE, SKIP, STOP). It returns only accepted entries and writes image-check.json.
- INPUT has optional boolean `settings.deleteDetections` and `settings.deleteAnnotations`, both defaulting to false. These saved options delete the chosen object types from the run's selected project images before downstream steps and save the image data. Confirm the intended image IDs and deletions before running a workflow with either enabled.
- IMAGE_PREPARATION uses channels (names in output order, empty keeps all), projection (NONE, MAX, MEAN, MIN, SUM, MEDIAN, STANDARD_DEVIATION), crop (NONE or ANNOTATIONS), and optional annotationClass. It writes new OME-Zarr entries. When using annotations, an OBJECTS input can route the entries.
- DENOISE, DECONVOLVE, UNMIX and IMAGE_PREPARATION default to `settings.keepOutputInProject=false` for new steps. Use false explicitly in generated JSON. Set true only when requested. Preserve saved choices when editing. Older files without the key keep their previous behavior. Downstream steps can use the output during the run, and its image files stay in the run folder. Temporary entries are released even after failure or cancellation. Open temporary images with unsaved edits are retained.
- INTERACTIVE_ANALYSIS can be left unconfigured for a first run. It is deferred while upstream steps produce measurements. Open its Settings in the editor after the run. The same dialog can preview the plot from that run, and the saved chart is used on the next run.
- CHANNEL_THRESHOLD (Single Channel Threshold) reads one 2D IMAGES input and emits IMAGES and OBJECTS. Use the exact channel name in channel and method MANUAL with a finite threshold or OTSU, TRIANGLE, LI, YEN, MAX_ENTROPY, ISODATA or MEAN. Automatic thresholds use a 256-bin histogram per image with optional histogramMin and minimumThreshold in raw units. downsample defaults to 1. Bright pixels are strictly above the cutoff. growFraction in (0,1] defaults to 1. Values below 1 allow weaker connected pixels while retaining a strong seed. closeRadius and openRadius are in analysis pixels. minimumArea and minimumSeedArea use µm² when calibrated and original px² otherwise. Choose className for the annotations. Flags fillHoles, replacePrevious, stopIfEmpty, exclusiveRegions and storeOutline default to false. Enable replacement only for prior annotations tagged by this workflow and step. Before an annotation-limited detector, use stopIfEmpty and exclusiveRegions to protect against accidental whole-image inference and unrelated objects. Inspect threshold.json. Use MEASURE_OBJECTS for all-channel measurements.
- PIXELS applies a saved project pixel classifier and creates annotations or detections. Read the Pixel Classifier skill for region and creation options. Enable `measurements` and connect `MEASUREMENTS` to route shape and intensity measurements to CI Analysis.
- OBJECT_CLASSIFIER uses classifier (an exact project classifier name), resetExisting, and requireMeasurements. Native object classifications are saved to the entry. Link the OBJECTS or MEASUREMENTS output to Analysis or Export.
- MEASURE_OBJECTS (Measurements) uses boolean `shape` and `intensity`, both true by default. Choose at least one group. All annotations, detections and cells and all channels are measured at full resolution.
- EXTRA_MEASUREMENTS uses boolean `shape`, `intensity` (default true), `spatial`, `relationships`, `colocalization` and `distance` (default false). Spatial measurements require XY calibration and positive `radius` in µm (default 50). Colocalization requires two or more channels. Extra columns in QuPath begin with `Extra:`. Set `distance` to true for the former SPATIAL_MEASUREMENTS mode. It uses `objectType`, optional exact `sourceClass` and `targetClass`, `measurementName` without units, and `mode` (ANNOTATION_BOUNDARY, SIGNED_ANNOTATION_BOUNDARY, NEAREST_DETECTION). It uses the nucleus centroid when present, stays within the same Z slice and time point, excludes the source itself for nearest-detection distances, and appends `(µm)` or `(px)` to the measurement name. A missing target leaves the value absent.
- FILTER_OBJECTS combines the supplied rules for `objectType`. Use an optional exact `sourceClass`, optional inclusive `minimum` or `maximum` with `valueSource` (MEASUREMENT, AREA_MICRONS, AREA_PIXELS), an exact `measurement` for the MEASUREMENT option, and `region` (ANY, INSIDE, OUTSIDE) with optional exact `annotationClass`. Location uses the object centroid and area annotations on the same Z/time plane. Set `action` to LABEL with `labelClass`, or to REMOVE to delete matching objects. Missing measurements or reference regions are skipped. Confirm intended removals before running.
- With CI Workflow 0.1.55, set distance=true and supply distances as an array of rules for several distances in one EXTRA_MEASUREMENTS step. Each rule has objectType, sourceClass, mode, targetClass and a distinct measurementName without units. Use shape=false and intensity=false for distances alone. The older single-rule format remains supported. The per-image report lists distances in rule order.
- CI Pixel Classifier 0.3.6 adds measurementMode to PIXELS. With measurements=true, CLASSIFIER preserves the existing resolution, FULL_RESOLUTION measures new objects at native resolution, and FULL_RESOLUTION_WITH_ANNOTATIONS also measures every area annotation in the image. Choose this last mode only when remeasuring those annotations is intended.
- MEASURE_OBJECTS, EXTRA_MEASUREMENTS and FILTER_OBJECTS accept IMAGES, OBJECTS or MEASUREMENTS and emit OBJECTS and MEASUREMENTS. They save changes to the routed project entries and write per-image JSON reports.
- GROOVY is the QuPath Script step. Read `qupath-ci-groovy` for script settings, execution and outputs. Place it before Analysis to save classifications or measurements that the analysis will read.
- ANALYSIS uses a descriptive filename ending in `.py`, `.R`, or `.groovy` in `settings.scriptName` alongside the source in `settings.script`. Read the installed CI Analysis skill for the script contract and plot formats.
- EXPORT writes optional OME-Zarr images (images), annotation instance labels (annotations), detection instance labels (detectionLabels), annotation CSV (annotationMeasurements), and detection CSV (detectionMeasurements). Label indices link mask IDs to QuPath object IDs.
- SAVE_RESULTS accepts one or more RESULTS links from steps with an active Results output. Examples include ANALYSIS, INTERACTIVE_ANALYSIS, TRACKASTRA and CONFLUENCE. Optional text, tables, plots and images flags select loose files, defaulting to all four. Tables are saved as CSV, including TSV input tables. Set pdf to true for a combined PDF and use pdfText, pdfTables, pdfPlots and pdfImages to control its sections independently. New runs use <project>/ci-workflows/<workflow name>/runs/<date-time>.
- OMERO_RESULTS (Send to OMERO) accepts only RESULTS from ANALYSIS. It attaches selected plots, CSV tables and console logs to the configured OMERO plate or dataset. Read `qupath-ci-omero` before configuring it.

Save with `workflow_save`. Check `selected_image_ids` in `workflow_context` before starting a run.
Use `workflow_run` only for one intended project image. If multiple images are selected or requested,
report that in chat and ask the user to start the saved workflow with **Run workflow** in QuPath.
Poll `workflow_status` for progress and the result folder. A manual multi-image analysis runs once
on combined measurements with project image names and IDs.

## Graph editing

CI Workflow 0.1.57 and later show one Data socket in each direction for image, object and measurement routes. Gold Results stays separate. Hover over the socket or wire for types and counts. In workflow JSON and MCP keep the typed ports from workflow_context. Never serialize DATA. Preserve existing links and bends even when several types share one visible line. When creating a new graph use the most specific compatible type required by the receiver. For example, connect MEASUREMENTS for a filter threshold and OBJECTS for object assignment. Each source branch that must finish first needs a connection.

Interpret all CI step skills the same way. The types listed in step references describe the stored graph and adapter contract. In the editor, connect Data once per source and destination for IMAGES, OBJECTS or MEASUREMENTS. Use Results separately for RESULTS, even when the same pair also shares Data. Do not remove typed links just because they look redundant. Read the step settings as well as workflow_context. A bypass forwards only matching inputs, HCS labels are optional and measurement output can be disabled. For a measurement threshold verify the exact column on the routed objects. Tooltip counts cover the entries at that step and can exceed the final filtered count.

When checking a saved demo, validate the original graph and its active ports, then reopen the saved copy and compare the selected entries, links, settings, positions, preview sizes and groups. Checking connections does not require running scripts, clearing objects, sending results or repeating a plate run. Distinguish a graph check from a new analysis. Never start multiple images or plates via MCP.

Preserve the optional top-level `editor` object when editing workflow JSON. Its boxes, groups and routes are display settings. Groups contain ordinary step IDs, not nested executable steps. Keep the existing typed links and never add routing points as processing nodes. Run workflow processes the selected inputs afresh and repeats any configured source cleanup. Use Test to here for a limited test on a copy. Auto Arrange stacks steps in columns or wraps rows, resizes cards by preview when enabled and replaces existing route points. Grouping is opt-in. In 0.1.58 use Auto Arrange → Route connections only to replace visible bends while preserving steps, boxes, groups and typed connections. The canvas checks the displayed paths against current card sizes and can detour around a changed preview without modifying the saved file. If a port is covered or there is no clear path, identify the blocked endpoints and leave the layout unchanged. Only move steps with user approval when positions must stay fixed. Preserve route keys as source/target/PORT with the actual stored port. In 0.1.59 Snap to grid starts on. Opening an existing workflow preserves all coordinates. Turn it off and on again to align existing origins to the 20-unit grid. When resizing, the dragged edges snap, including the bottom edge of previews and the right edge of compact cards. Zoom ranges from 10% to 300%. Undo/redo is limited to editor changes and cannot restore deleted objects or undo exports. Dragging a connection endpoint to empty canvas disconnects it. Live previews follow only the active step and Project images. Wait for the current run to supply each output preview. Measurements and Extra Measurements show counts and means per field.

In 0.1.59 Ctrl-click cards or drag a selection rectangle from empty canvas. Ctrl-drag adds more cards. Drag a selected heading to move the selection and its internal bends in a single undoable edit. Use Group or Ctrl+G only for ungrouped processing steps. Sources and existing groups can move with the selection. Press Escape or click the background to clear it. Pan with Space-drag or the middle mouse button. The preview eye sits in the port row and turns dark green when off.

Drag a solid point to move a saved bend. A hollow point inserts a new bend. The editor can add temporary corners around visible steps. A red point indicates an invalid drop. Preserve manual routing unless the user asks for automatic routing. Route connections only deliberately replaces visible bends.

In 0.1.60 right-click a step for its context menu. Ctrl+C and Ctrl+V use a private clipboard within the workflow editor. Ctrl+D duplicates the selection without changing the clipboard. The new steps are selected. Delete removes all selected steps and their incident links after one confirmation. Undo restores one complete edit. The last source must remain. Project images is a singleton. A pasted branch can reuse that source when its settings match. Settings, bypass state, complete groups, preview boxes, internal typed links and bends are copied. Object assignment IDs inside the selection are remapped. Review literal step IDs in scripts and reconnect external data before running.

Snap to grid aligns cards and applies to manual bend insertion and dragging. Automatic paths in Auto Arrange, Route connections only and on-screen detours follow the exact port heights and available space. Turning the grid on preserves saved bends. Use Route connections only to recalculate old routes without moving steps.

## Script-free object assignment

Connect both SEGMENTATION steps to the same image source. Both OBJECTS outputs feed EXTRA_MEASUREMENTS. Use `replacePrevious` on each segmentation step to replace its own tagged detections when requested. Preserve unrelated project edits. Project images delete flags are broader and are not necessary for this pattern. Use new projects for untagged legacy results or review them first.

For assignment only, use `{"shape":false,"intensity":false,"assignment":{"enabled":true,"target":"CELLS","rule":"CENTROID","childStep":"aggregates","parentStep":"nuclei","prefix":"Aggregates","minimum":1,"classify":true,"childLabel":"Aggregate"}}`. Adapt step IDs to the graph. Targets can be CELLS, NUCLEI, CYTOPLASM, ANNOTATIONS or DETECTIONS. MAX_OVERLAP chooses the largest intersected area. Optional childClass and parentClass select exact classes. Avoid class filtering when reclassifying. Counts and positivity are stored on targets. Detections carry assignment and target IDs. Connect its MEASUREMENTS output to INTERACTIVE_ANALYSIS for percentages and plots. No report or Results action is produced by EXTRA_MEASUREMENTS. Use CI Analysis 0.5.13 for threshold charts. POSITIVE and PLATE_POSITIVE pool finite X values. The default comparison is GT with threshold 0. Accept GT, GE, LT or LE and a finite numeric threshold. Include positive and negative targets in the denominator. BOX and VIOLIN accept unit OBJECT, IMAGE_COUNT, IMAGE_MEAN or IMAGE_POSITIVE. For a binary flag choose IMAGE_POSITIVE, axis PERCENT or FRACTION and group IMAGE_GROUP. Use axis LOG only for strictly positive observations. Plot previews page independently of images. Saved run results belong to the selected workflow snapshot. Runs shows recursive file sizes. Use Manage runs to sort and select multiple snapshots for deletion. Confirm timestamps and linked project images in QuPath. The total excludes files outside run folders. Interactive graphs use linked preview navigation. Stored preview references are not analysis inputs.

## Current editor and storage
Opening the editor can restore a recent workflow for the current project. Check workflow_context and workflow_read before writing or running. A bypassed step has a dark grey background. Do not execute HCS runs through workflow_run. Start them with Run workflow in QuPath. New HCS_PLATE steps default to keepOutputInProject=false for a separate field project. Mixed plate and project sources require true on all plates. HCS_PLATE_QUALITY can take both IMAGES and OBJECTS. HCS downstream outputs use up to four levels with Blosc Zstandard. Use --hcs for individual fields with compact_ngff.py. Verify ngff-storage.log. OMERO thumbnail generation depends on the importer, not the workflow.


## Reference

- CHANNEL_THRESHOLD (IMAGES → IMAGES, OBJECTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-channel-threshold

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#workflow

- INPUT (source → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-input
- HCS_PLATE (source → IMAGES, OBJECTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-hcs-plate
- CALIBRATION (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-calibration
- IMAGE_CHECK (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-image-check
- HCS_PLATE_QUALITY (IMAGES, OBJECTS → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-hcs-plate-quality
- IMAGE_PREPARATION (IMAGES, OBJECTS → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-image-preparation
- UNMIX (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-unmix
- DENOISE (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-denoise
- DECONVOLVE (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-deconvolve
- PIXELS (IMAGES → IMAGES, OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-pixels
- TRACKASTRA (OBJECTS → OBJECTS, MEASUREMENTS, RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-trackastra
  Requires 2D + time and saved detections. Read qupath-ci-trackastra for model, device, timing and overlay options.
- WATERSHED (IMAGES → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-watershed
  Use native QuPath Watershed Cell Detection on the full first Z and T plane. Configure with a representative image and use its visible native parameters (e.g. detectionImageBrightfield, requestedPixelSizeMicrons, minAreaMicrons, maxAreaMicrons, threshold, cellExpansionMicrons, makeMeasurements). Choose a matching fluorescence channel for fluorescence images. Only connect Measurements if makeMeasurements is enabled. Repeated runs append cells unless the source clears previous objects. Ask before clearing user annotations.
- SEGMENTATION (IMAGES → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-segmentation
- OBJECT_CLASSIFIER (IMAGES, OBJECTS, MEASUREMENTS → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-object-classifier
- FILTER_OBJECTS (IMAGES, OBJECTS, MEASUREMENTS → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-filter-objects
- MEASURE_OBJECTS (IMAGES, OBJECTS, MEASUREMENTS → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-measure-objects
- EXTRA_MEASUREMENTS (IMAGES, OBJECTS, MEASUREMENTS → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-extra-measurements
- GROOVY (IMAGES, OBJECTS, MEASUREMENTS → IMAGES, OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-groovy
- CONFLUENCE (IMAGES, OBJECTS → IMAGES, RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-confluence
- INTERACTIVE_ANALYSIS (IMAGES, OBJECTS, MEASUREMENTS → RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-interactive-analysis
- ANALYSIS (IMAGES, OBJECTS, MEASUREMENTS, RESULTS → RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-analysis
- EXPORT (IMAGES, OBJECTS, MEASUREMENTS → sink) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-export
- DRIFT_CORRECTION (IMAGES → IMAGES) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-drift-correction
- MEASURE_FRAMES (IMAGES → MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-measure-frames
- COMPARE_SEGMENTATIONS (OBJECTS → RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-compare-segmentations
- PLATE_ANALYSIS (MEASUREMENTS → RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-plate-analysis
- TRACK_ANALYSIS (RESULTS, MEASUREMENTS → RESULTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-track-analysis
- SAVE_RESULTS (RESULTS → sink) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-save-results
- OMERO_RESULTS (RESULTS → sink) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-omero-results

When a desktop INPUT step carries an optional projectImages array, preserve its ordered id and name strings. Reopening the graph restores those images only if every entry still matches. Use Choose images to repair a stale selection. MCP and headless inputs remain explicit. For HCS sources use the Plate overview tab to inspect acquired wells and Select acquired to replace the shared selection with wells from the displayed plate.

Use the chevron in the header to collapse the editor. Results can reopen saved outputs during layout edits. A changed workflow must be run again to refresh those results. Dense previews plot all matching objects on the first Z and T plane. Send to OMERO can be bypassed to demonstrate an export branch without contacting a server.

## Validation and bypass

Use workflow_validate before running. Missing required settings block a run. Interactive Analysis can defer until measurements exist. A bypass forwards only entries delivered on the same input port. A bypassed step cannot generate a new result or new measurements. A saved desktop projectImages selection is optional. MCP and headless runs use their explicit inputs.

## Desktop test mode

Use the editor's Check inputs for read-only inspection. For a rehearsal use Test on a copy or Inspect → Test to here. The test isolates one saved image, crop, time interval or HCS well. It skips Send to OMERO and defaults to excluding scripts. Scripts run with real user privileges. Do not equate workflow_run with a test. It runs on actual data. Confirm the selected scope and any deletion options before a normal run.

## Presenting a saved run

Direct users to Runs → Export animated workflow… in the desktop editor. Choose one image or plate field, review the run-wide results and the editable pseudocode, then save an offline HTML file. The default longest side is 1440 pixels. For HCS sources, Plate overview and template defaults to one field per recorded well of the same plate and replicate. For multiple fields choose Fields per well and set a cap or All. The starting field is always included. Select a thumbnail to start that field. Use Field to change fields in the same well. Check Estimated HTML after changing the fields, frame limit, resolution or results. This background estimate uses samples. Additional images (px) applies to all fields except the starting field and defaults to Automatic. A fixed maximum side from 256 to 2048 pixels can exceed the media budget. Reduce it, include fewer fields or use Automatic if warned. The saved size appears after export. Check About this run for any reduction in preview resolution. Click a well in either view to follow that field. Use the Plate button to return. The original run-wide plots and table excerpts stay unchanged. Disable it for a single-field view. The recorder uses animation.zip and saved output files. Historical overlays may depend on current project objects. Never assume a displayed field limits a connected batch analysis. Review credits and identifying information before sharing. The HTML player does not execute workflow scripts.

## Workflow review in 0.1.45

Select a step heading to inspect counts, branch differences and time by phase. A step reports only phases it can time separately. Processing includes other work inside its adapter. The run stores step-statistics.json. The workflow_status response includes metrics. Use Inspect → Estimate export for expected image stores, label layers, tables and approximate uncompressed volume. The estimate uses the source dimensions before crops and 4 bytes per pixel or label. Table sizes that depend on new objects remain unknown.

Check inputs before a run. CI HCS 0.1.21 adds per-well field counts including replicates. The estimate uses one example per selected well. Check inputs also identifies missing channels on derived images, unsupported colocalization and absent crop annotations. Image Quality Check uses full coverage unless Quick sample is selected. The decision uses the aggregate fraction per channel. The quality report includes the finite sample count and worst sampled frame.

Run analysis only requires the same source selection, groups and upstream settings. Editing plots alone is supported.

## Batch processing in 0.1.46

Extra Measurements now indexes each candidate by its ROI bounds before applying the existing exact centroid or overlap rule. Assignment thresholds, tie-breaking, classifications and measurement names are unchanged.

With CI DL Segmentation 0.4.18, Inspect shows how much histogram measurement time overlapped the next image. The time bar counts shared intervals once. See segmentation-metrics.json for gross measurements, overlapSeconds and pipelinedFields. The workflow runner still processes a whole step before starting the next step.

## Reports and time series in CI Workflow 0.1.47

Use the following steps to replace common analysis scripts. See the [workflow guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-reference) for connections, examples and prerequisites.

- **CI Drift Correction** requires the [separate extension](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-drift-correction). Use a stationary reference channel before segmentation. Choose XY or XYZ, inspect drift.csv and exclude zero-filled edges from quantitative comparisons. Leave `keepOutputInProject` false unless the user requests retention.
- **Measure Frames** accepts Images. Set one raw threshold or one per channel. Configure Z handling, a time unit and optional strictly increasing frame times. Select Annotations and the Frame measurements class downstream. Use Interactive Analysis for time plots and autocorrelation.
- **Compare Segmentations** accepts exactly two Data connections carrying OBJECTS from distinct steps on the same images. It caches the objects at each output during the run, matches each object at most once and reports overlap, missed objects and split or merge candidates. Treat the first source as a reference only if its labels have been validated. Analysis-only replay cannot reconstruct the snapshots.
- **Plate Analysis** and **Track Analysis** require CI Analysis 0.5.16 or later. Connect per-object Measurements with well IDs for a plate report. For trajectories, provide Results from one CI Trackastra step and optionally CI Confluence Results. Connect Measurements for shape or signal. Use Save Results for report files.
- With Interactive Analysis, choose SuperPlot for experiments with known independent replicates. The sample size is the number of biological replicates per condition. Never infer independence from image or field counts.

Use settings.mode = XY or XYZ for DRIFT_CORRECTION and a one-based referenceChannel. For MEASURE_FRAMES set thresholds, names, times and timeUnit when overriding defaults. zMode ALL uses the complete stack. For COMPARE_SEGMENTATIONS use iou in (0,1], default 0.5. Use reference only for curated labels. For PLATE_ANALYSIS with a binary measurement choose statistic POSITIVE and threshold 0.5. For TRACK_ANALYSIS set minFrames and movie as needed. Validate the graph before execution.

### Comparing more than one input

Use **Include other project images by group** to make the source view interactive. It is off by default. Choose a cap per group and an additional image size. The starting image always occupies one slot in its group. The presentation includes the image names, group labels and available replicate IDs. For older runs the project can supply current labels. Use Images to change the selected example. The report remains the original run-wide result.

The animated graph highlights connected ports by data type. Select a branch in the inputs view to return to its source. Use Split view on compatible image steps. A recorded drift CSV supplies the XY trace and the Z offset at each displayed frame.

With **Data charts and table excerpts** enabled, the viewer can replay measurements, group comparisons, histograms, time series, plate responses, segmentation matches and SuperPlot aggregation. Select a metric to inspect it. These views use recorded values and supplement the saved plots. A SuperPlot goes from field observations through technical and biological means to condition means. Its n counts independent replicates. The image picker never recomputes these summaries.

### Results in a workflow

Open **Results** on the step whose output you want to inspect. Interactive Analysis, CI Trackastra and Compare Segmentations identify the source in both the title bar and heading. Only a scripted CI Analysis run opens **Script Results**. Plate Analysis and Track Analysis keep their own report viewers.

For object counts over time, connect the detector, filter or tracker **Measurements** output to Interactive Analysis and select **Time series → Object count**. For pixel intensities or thresholded areas and volumes over time, use **Measure Frames** directly on **Images**. It works even without detected objects or tracks.

In CI Workflow 0.1.50 and later, check the recorded overlay count under Saved run. New animation.zip archives store compact per-field layers and reuse identical paths. No run-wide overlay quota applies. Keep the separate HTML media budget in mind. The overlay count describes display snapshots, including marker views for dense fields. Older runs can reconstruct missing layers from the current project. Check About this run for warnings. Never describe a reconstructed overlay as an original snapshot.

CI Workflow 0.1.51 preserves all recorded display contours in the offline HTML, including additional plate fields and grouped images. Automatic resolution may reduce preview pixels or sample fewer frames. It does not replace saved paths with markers. Each extra image has an independent compressed packet and can reuse matching paths across layers. The player decodes a single packet when you choose the image. An archive that contains only marker positions cannot supply missing outlines. The HTML media budget still applies. If a selection cannot fit, use fewer fields or images or lower the resolution. Re-export an earlier run to use the new player.

## Portable Bilayers and BIOMERO workflows

CI Workflow 0.1.52 adds **Bilayers…** next to **Save As**. Export a copy of the current graph as a new `.ciworkflow.zip`. For unattended packaging, run `qupath.ext.ciworkflow.WorkflowBundle <workflow.json> <new.ciworkflow.zip> [project-directory] [--all-wells] [--worker-models]` with the QuPath and CI extension JARs on the classpath. There is no MCP upload command.

- Use one Project images or HCS Plate source. BIOMERO supplies the OME-Zarr inputs. Choose a matching template for a plate or explicitly select every acquired well. Saved project selections and manual per-image SuperPlot rows do not follow a new dataset.
- Add **Export** for final pixels, labels or measurements. Connect **Save Results** for formatted analysis outputs. The worker always treats intermediate images and fields as temporary. Remove or bypass **Send to OMERO**. Choose the optional offline replay in Bilayers.
- Bundle project classifiers and custom weights only when licensed to share them. Selecting worker models requires matching paths beneath the worker's `QUPATH_BASE/models`. Verify scripts and model provenance. Passwords and personal paths in scripts or third-party files require manual review. A checksum detects accidental changes and cannot establish trust.
- Use the Bilayers launcher for verification, extraction and input binding. User-authored scripts are disabled in worker mode unless the trusted deployment enables `QUPATH_CI_ALLOW_SCRIPTS=1`. Never enable code execution for an untrusted upload.
