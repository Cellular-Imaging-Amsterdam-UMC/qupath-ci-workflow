---
name: qupath-ci-workflow
description: Build, validate and run typed QuPath workflow graphs.
---

# Workflow

Use `workflow_context` to get project entry IDs and saved filenames. Read an existing graph with `workflow_read`. Graph JSON v1 has `steps` with `id`, `kind`, `x`, `y`, `settings` and optional `bypass`, and `links` with `source`, `target` and `port`. Port values are `IMAGES`, `OBJECTS`, `MEASUREMENTS` and `RESULTS`. An omitted port means `IMAGES`.

The `step_kinds` field in `workflow_context` lists the installed workflow editor's supported kinds and their ports.
Unavailable extensions are omitted from `step_kinds`. A saved graph can still contain those steps, shown as **Missing** in the editor. Validate imported graphs on the target installation and resolve missing extensions and DL models before starting a run.

Use `INPUT` for existing project images or `HCS_PLATE` for a local HCS screen. Both emit `IMAGES` and need no incoming connection. Read `qupath-ci-hcs-ome-zarr` for HCS configuration. HCS runs start in the QuPath GUI after the user checks the saved well selection. `ANALYSIS` emits `RESULTS` for a `SAVE_RESULTS` step. Wire matching ports. SEGMENTATION emits OBJECTS and MEASUREMENTS. Link multiple segmentation steps to the same Analysis measurements port to merge their rows, with the CI Workflow step column identifying their source. Route image processing from the preceding image output. CALIBRATION writes positive X/Y pixel sizes (µm), optional Z spacing (µm), and optional frameSeconds to the entries. Prefer denoising, deconvolution and unmixing before creating objects. Use `ci_read_skill` for the available step contracts.

- IMAGE_CHECK uses calibration, channels (exact names), saturation, maxPercent, optional ceiling, and onFailure (CONTINUE, SKIP, STOP). It returns only accepted entries and writes image-check.json.
- INPUT has optional boolean `settings.deleteDetections` and `settings.deleteAnnotations`, both defaulting to false. These saved options delete the chosen object types from the run's selected project images before downstream steps and save the image data. Confirm the intended image IDs and deletions before running a workflow with either enabled.
- IMAGE_PREPARATION uses channels (names in output order, empty keeps all), projection (NONE, MAX, MEAN, MIN, SUM, MEDIAN, STANDARD_DEVIATION), crop (NONE or ANNOTATIONS), and optional annotationClass. It writes new OME-Zarr entries. When using annotations, an OBJECTS input can route the entries.
- DENOISE, DECONVOLVE, UNMIX and IMAGE_PREPARATION support boolean `settings.keepOutputInProject` (default true). Set it to false for an intermediate output you want removed from the project list after a successful run. Downstream steps can use the output during the run, and its image files stay in the run folder. Failed or stopped runs retain their entries, as do open temporary images with unsaved edits.
- OBJECT_CLASSIFIER uses classifier (an exact project classifier name), resetExisting, and requireMeasurements. Native object classifications are saved to the entry. Link the OBJECTS or MEASUREMENTS output to Analysis or Export.
- MEASURE_OBJECTS adds native shape and intensity measurements to existing objects. Set `objectType` (CELLS, DETECTIONS, ANNOTATIONS), `shapeFeatures` (AREA, LENGTH, CIRCULARITY, SOLIDITY, MAX_DIAMETER, MIN_DIAMETER, NUCLEUS_CELL_RATIO), `intensityStatistics` (MEAN, MEDIAN, MIN, MAX, STD_DEV, VARIANCE), `compartments` (CELL, NUCLEUS, CYTOPLASM, MEMBRANE), `channels` (exact names, empty for all), and `downsample` (at least 1). Supply empty lists to disable shape or intensity. Non-cell objects use their ROI for intensity.
- SPATIAL_MEASUREMENTS uses `objectType`, optional exact `sourceClass` and `targetClass`, `measurementName` without units, and `mode` (ANNOTATION_BOUNDARY, SIGNED_ANNOTATION_BOUNDARY, NEAREST_DETECTION). It uses the nucleus centroid when present, stays within the same Z slice and time point, excludes the source itself for nearest-detection distances, and appends `(µm)` or `(px)` to the measurement name. A missing target leaves the value absent.
- FILTER_OBJECTS combines the supplied rules for `objectType`. Use an optional exact `sourceClass`, optional inclusive `minimum` or `maximum` with `valueSource` (MEASUREMENT, AREA_MICRONS, AREA_PIXELS), an exact `measurement` for the MEASUREMENT option, and `region` (ANY, INSIDE, OUTSIDE) with optional exact `annotationClass`. Location uses the object centroid and area annotations on the same Z/time plane. Set `action` to LABEL with `labelClass`, or to REMOVE to delete matching objects. Missing measurements or reference regions are skipped. Confirm intended removals before running.
- MEASURE_OBJECTS, SPATIAL_MEASUREMENTS and FILTER_OBJECTS accept IMAGES, OBJECTS or MEASUREMENTS and emit OBJECTS and MEASUREMENTS. They save changes to the routed project entries and write per-image JSON reports.
- GROOVY is the QuPath Script step. Read `qupath-ci-groovy` for script settings, execution and outputs. Place it before Analysis to save classifications or measurements that the analysis will read.
- ANALYSIS uses a descriptive Python filename in `settings.scriptName` (for example `channel-1-cell-counts.py`) alongside the Python source in `settings.script`. Read the installed CI Analysis skill for the script contract and plot formats.
- EXPORT writes optional OME-Zarr images (images), annotation instance labels (annotations), detection instance labels (detectionLabels), annotation CSV (annotationMeasurements), and detection CSV (detectionMeasurements). Label indices link mask IDs to QuPath object IDs.
- SAVE_RESULTS accepts one or more RESULTS links from ANALYSIS steps. Optional text, tables, plots and images flags select loose files, defaulting to all four. Tables are saved as CSV, including TSV input tables. Set pdf to true for a combined PDF and use pdfText, pdfTables, pdfPlots and pdfImages to control its sections independently. New runs use <project>/ci-workflows/<workflow name>/runs/<date-time>.

Save with `workflow_save`. Check `selected_image_ids` in `workflow_context` before starting a run.
Use `workflow_run` only for one intended project image. If multiple images are selected or requested,
report that in chat and ask the user to start the saved workflow with **Run workflow** in QuPath.
Poll `workflow_status` for progress and the result folder. A manual multi-image analysis runs once
on combined measurements with project image names and IDs.
