---
name: qupath-ci-workflow
description: Build, validate and run typed QuPath workflow graphs.
---

# Workflow

Use `workflow_context` to get project entry IDs and saved filenames. Read an existing graph with `workflow_read`. Graph JSON v1 has `steps` with `id`, `kind`, `x`, `y`, `settings` and optional `bypass`, and `links` with `source`, `target` and `port`. Port values are `IMAGES`, `OBJECTS`, `MEASUREMENTS` and `RESULTS`. An omitted port means `IMAGES`.

Keep one `INPUT` step. `ANALYSIS` emits `RESULTS` for a `SAVE_RESULTS` step. Wire matching ports. SEGMENTATION emits OBJECTS and MEASUREMENTS. Link multiple segmentation steps to the same Analysis measurements port to merge their rows, with the CI Workflow step column identifying their source. Route image processing from the preceding image output. CALIBRATION writes positive X/Y pixel sizes (µm), optional Z spacing (µm), and optional frameSeconds to the entries. Prefer denoising, deconvolution and unmixing before creating objects. Use `ci_read_skill` for the available step contracts.

- IMAGE_CHECK uses calibration, channels (exact names), saturation, maxPercent, optional ceiling, and onFailure (CONTINUE, SKIP, STOP). It returns only accepted entries and writes image-check.json.
- IMAGE_PREPARATION uses channels (names in output order, empty keeps all), projection (NONE, MAX, MEAN, MIN, SUM, MEDIAN, STANDARD_DEVIATION), crop (NONE or ANNOTATIONS), and optional annotationClass. It writes new OME-TIFF entries. When using annotations, an OBJECTS input can route the entries.
- OBJECT_CLASSIFIER uses classifier (an exact project classifier name), resetExisting, and requireMeasurements. Native object classifications are saved to the entry. Link the OBJECTS or MEASUREMENTS output to Analysis or Export.
- EXPORT is a terminal step. Select one or more of images, annotations, annotationMeasurements, and detectionMeasurements. Export writes files, summary.json and workflow-run.json under the export step folder.
- SAVE_RESULTS accepts one or more RESULTS links from ANALYSIS steps. No settings are needed to save original files. Set pdf to true for a single combined report. Locate results in the path returned by workflow_status, under the save step's results folder. New runs use workflow runs/<workflow name>/<date-time> in the project.

Save with `workflow_save`, then start the chosen saved graph and image IDs with `workflow_run`. Poll `workflow_status` for progress and the result folder. A multi-image analysis runs once on combined measurements with project image names and IDs.
