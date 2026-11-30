# CI Workflow for QuPath 0.7

Open **Extensions → CI Workflow → Open Workflow…** with a local project.
Select one or more images. The example graph connects CI Denoise, CI DL
Segmentation and CI Analysis. Add a step from the toolbar, connect an output
socket to an input socket, or use the keyboard-accessible **Connect…** control.
Drag a step by its header. Use **Settings…** to configure it with the
corresponding extension's controls. Save the graph to `ci-workflows/<name>.json`
beside the QuPath project.

Run processes the complete input set at each step. Image sets flow along
connections. A step with multiple incoming connections receives their union
by project entry ID. Analysis is a report sink. On multiple images it runs
one Python script with the combined annotation and/or detection tables. The
tables include the project image name and ID. Single-image runs also support
image overlays.

| Step | Input | Output |
| --- | --- | --- |
| Project images | Project selection | Image set |
| CI Denoise | Image set | Denoised project entries |
| CI Deconvolve | Image set | Deconvolved project entries |
| CI Spectral Unmixing | Image set with compatible fluorescence channels | Unmixed project entries and JSON reports |
| CI DL Segmentation | Image set | The same entries with saved detections or annotations |
| CI Pixel Classifier | Image set and a trained classifier saved in the project | The same entries with saved classified objects |
| CI Analysis | Image set with measurements | One CI Analysis run archive |

CI Tools Compare is an interactive viewer. An image-producing CI Tools
operation can later use the same workflow adapter contract. The graph runs
prediction and application, while classifier and segmentation training remain
available in their original workspaces.

The footer shows overall progress. Active blocks show progress and an ETA
once there is enough information to estimate time across multiple images.
Results are stored in `ci-workflows/runs/run-*/`. Stopping a run preserves
the outputs already saved. Save edits to the active image before running.

## Local MCP

Install the separate [CI MCP Server](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-mcp-server)
extension. The workflow window activates its tools for the current local
project. Its **Local MCP…** button opens the shared server controls and
client setup command. Available tools list project image IDs, inspect and save
workflow JSON, run a saved workflow, report progress and stop a run.

## Build

Use JDK 25, Node 24 and pnpm. Build the offline Rete.js assets before the JAR.

```powershell
pnpm --dir web install --frozen-lockfile --ignore-scripts
pnpm --dir web run build
.\gradlew.bat jar
```

To compile against a local QuPath 0.7.0 installation, add
`-PqupathAppDir=C:/path/to/QuPath/app`. The JAR bundles the Rete assets.
Put it and CI MCP Server in the QuPath extensions folder alongside the
workflow-enabled builds of your chosen CI extensions. Keep one JAR per
extension. The workflow integrations are in the respective extension
repositories.

`tools/Test-Standalone.ps1` uses the sibling local checkouts and the
`qp-lessons` TIFF fixtures. It opens an isolated QuPath profile, renders the
Rete graph, runs a two-image denoise → segmentation → aggregate analysis
workflow through MCP, and checks the resulting archive. It also verifies
spectral unmixing, deconvolution, saved pixel classifiers and a CI Analysis
script run using the same MCP server.
