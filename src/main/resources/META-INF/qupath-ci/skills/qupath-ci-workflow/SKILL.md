---
name: qupath-ci-workflow
description: Build, validate and run typed QuPath workflow graphs.
---

# Workflow

Use `workflow_context` to get project entry IDs and saved filenames. Read an existing graph with `workflow_read`. Graph JSON v1 has `steps` with `id`, `kind`, `x`, `y`, `settings` and optional `bypass`, and `links` with `source`, `target` and `port`. Port values are `IMAGES`, `OBJECTS` and `MEASUREMENTS`. An omitted port means `IMAGES`.

Keep one `INPUT` step. `ANALYSIS` is a terminal report step. Wire matching ports. SEGMENTATION emits OBJECTS and MEASUREMENTS. Link multiple segmentation steps to the same Analysis measurements port to merge their rows, with the CI Workflow step column identifying their source. Route image processing from the preceding image output. CALIBRATION writes positive X/Y pixel sizes (µm), optional Z spacing (µm), and optional frameSeconds to the entries. Prefer denoising, deconvolution and unmixing before creating objects. Use `ci_read_skill` for the available step contracts.

Save with `workflow_save`, then start the chosen saved graph and image IDs with `workflow_run`. Poll `workflow_status` for progress and the result folder. A multi-image analysis runs once on combined measurements with project image names and IDs.
