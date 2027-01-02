# CI Workflow for QuPath 0.7

## Synchronized spot previews in CI Workflow 0.1.71

Connect Spot Detection directly to Spot Tracking. When both previews show the same movie and processed frame range, either Play button starts the pair. Pause on either step or drag either slider to inspect a time point. Both card overlays advance together after loading. Open Settings and choose Preview to join the same timeline on a private copy. A different movie or a separate detector branch has its own timeline. Seeking and playback leave the saved settings and measurements unchanged.

## Spot movie previews in CI Workflow 0.1.70

On a Spot Detection or Spot Tracking card, use the time slider to inspect individual frames. Play loops through the processed range and Pause holds the current frame. The image controls below the slider select the movie.

Open Settings and choose Preview to compute the selected range on a temporary copy. The tracker uses the saved candidates. Adjusting a detection or tracking parameter stops playback. Choose Preview again to compare the same time point. Changing the frame range or start frame resets the position. Playback never edits the saved preview frame, project objects or results. The question-mark button opens the step guide.

## Spot Detection and Spot Tracking in CI Workflow 0.1.69

Use **Project images → Spot Detection → Spot Tracking** for single-Z fluorescence movies. Choose the channel, frame range and a distinct spot set for each branch. The first step looks for local maxima in a difference of Gaussians. The second matches those saved detections using motion-dependent gates, writes track IDs and draws short trails on the correct time planes. The tracking preview uses saved candidates on a private copy. In both settings windows the preview frame uses one-based numbering and zero selects the middle frame.

Install NumPy, OpenCV (cv2) and SciPy in the interpreter named by QUPATH_FULL_PYTHON, or in python on Windows or python3 elsewhere. The bundled isolated Python worker reads the selected channel directly from QuPath. It needs no model download. Spot Tracking requires square pixels calibrated in µm. For frame summaries, insert Measure Frames before detection and match its whole-image prefix in both steps. Reruns replace only the chosen spot set. Separate trail objects from spot counts.

For the desktop regression test, generate the moving-spot fixture with `python tools/spot_fixture.py <test-directory>`. Run `tools/Test-Spots.groovy` with the same isolated profile variables as the standalone smoke test, CI_WORKFLOW_TEST pointing to that directory, and JavaFX software rendering. The test checks 16 known tracks, both settings dialogs, a rejected parameter, non-mutating previews and two zoom levels. Use `tools/SpotReplayTest.java` with the resulting preview-test project folder to verify the offline overlays.

## Remove a saved workflow in CI Workflow 0.1.67

Open the saved workflow in its project. Return from a historical run with **Current workflow** and resolve any unsaved edits first. Choose **Runs → Delete workflow…**. Review the filename, run count, size and any project images backed by those runs. Cancel is the default.

Confirmation permanently removes the definition, its dated run folders and the listed project entries that depend on those files. Independent source images, files outside the runs and other workflows stay in place. Check other projects for shared files first. For individual runs, choose **Runs → Manage runs…**.

## Plot previews in CI Workflow 0.1.66

Turn on the eye on CI Analysis or Save Results. Drag a corner and release it, or zoom the canvas. The editor fits a PNG from the saved result to the available space and display scale in the background. The current plot stays visible while it resizes. Use the arrows or enter a result number to browse. Resizing does not run the analysis or change the saved figure.

Previews stop at the original resolution or 2560 pixels on either side. Use Results for the original figure. The editor keeps at most four compressed plots of up to 2 MB each in its navigation cache.

## Automatic input saving in CI Workflow 0.1.65

**Run workflow** saves changed QuPath project data for selected open images before applying the Project images deletion options. Unselected images are left alone. Check the deletion options before starting. If a save fails, the workflow stops before cleanup and the image remains marked as changed. Save any edits made during processing yourself. **Run analysis only** reads archived measurements and leaves open images alone. Save edits before using **Test** on a copy.

## Run scripts again and recover the editor

**Run analysis only** in CI Workflow 0.1.64 supports CI Analysis scripts with CI Analysis 0.5.20. Run the workflow once, edit your Python script in the CI Analysis settings and apply it. Hover over the button to check the source run. The current script reads archived measurement tables. Connected Save Results steps write a new run. Input cleanup, segmentation, measurements, image export and OMERO uploads are skipped. Scripts still have access to their own files and external resources. Check script changes before starting. Keep the workflow name, image selection and order, image groups, measurement table choices and upstream settings the same. The button also works after reopening when the latest full run has a successful analysis archive and a recorded input selection. Earlier runs can use a selection recorded by Save Results or Export. If the selection cannot be verified or the input tables changed, run the full workflow. For a live image in a Groovy script, use the full workflow.

If a drag sticks, press Escape. If the editor stops drawing, use **Extensions → CI Workflow → Recover workflow window** in QuPath or press **Ctrl+Shift+F5** on Windows. The recovery command replaces the workflow window and embedded web view while retaining the current graph, undo history and running analysis. An unfinished drag is cancelled. It requires a responsive QuPath application thread. **Reload editor** and F5 refresh only the web view. Large previews stay mounted during ordinary resizing. Automatic routing still keeps the socket coordinates independent of grid snapping.

## Stable step sizes

In CI Workflow 0.1.63, progress messages use a single status line. Hover over the line for the full text. Image and plot navigation share the fixed preview height. **Reload editor** sits beside **Open results** at the bottom right. Press **F5** for the same action.

## Run feedback in CI Workflow 0.1.62

A new run clears previous previews. Only results produced during that run populate output cards. Archived runs remain available under Runs. A failed step shows the error on its card, including the end of a script traceback. Use the elapsed time for long analyses. Batch estimates disappear when they expire. Press **F5** or choose **Reload editor** to rebuild the canvas without starting another run. The editor also attempts recovery after a page error or a missed heartbeat while focused. Recovery requires a responsive JavaFX application thread.

Use CI Analysis 0.5.19 or later for script progress. In a CI Analysis workflow step, print a line such as `print("CI_PROGRESS 35 Measuring regions", flush=True)` in Python. Use whole percentages from 0 to 100 in ascending order, followed by a short phase or item count. The editor reserves part of the step for collecting inputs, reading output and saving the archive. Scripts without markers still show these phases. Keep sensitive information out of progress messages and exception text.

## Single Channel Threshold in CI Workflow 0.1.61

Choose one named channel on a 2D image. Select Manual for a fixed raw threshold or choose Otsu, Triangle, Li, Yen, MaxEntropy, IsoData or Mean to compute a threshold per image. Set the growth fraction to 1 for a strict cutoff. Lower it to include weaker connected pixels around seeds. Closing and opening act on the binary mask only. Inspect the mask and the per-image thresholds in threshold.json. Use Measurements for native-resolution shape and channel intensities.

## Editing selections in CI Workflow 0.1.60

Right-click a card to open its menu. Ctrl+C and Ctrl+V copy and paste a selection inside the editor. Ctrl+D duplicates it without changing the clipboard. Delete asks once for the selection. Undo reverses each change in one operation. Copied steps keep settings, preview sizes, complete groups, internal links and bends. Each copy gets a fresh ID. Check literal IDs in custom scripts. Existing Project images sources with the same settings are shared.

Snap to grid aligns cards and applies to manual bend insertion and dragging. Automatic paths in Auto Arrange, Route connections only and on-screen detours follow the exact port heights and available space. Turning the grid on preserves saved bends. Use Route connections only to recalculate old routes without moving steps.

## Selection and manual routes in CI Workflow 0.1.59

Ctrl-click cards or drag a rectangle from empty canvas. Ctrl-drag adds to the selection. Drag a selected heading to move the selection and its internal routing points in one undoable edit. Select two or more ungrouped processing steps and press Ctrl+G to group them. Click the background or press Escape to clear the selection. Hold Space while dragging or use the middle mouse button to pan.

The eye between the ports is dark green when the preview is off. Drag a filled routing point to move it. The editor keeps user points when routing around obstacles and marks an invalid drop in red.

## Routing and resizing in CI Workflow 0.1.58

Auto Arrange → Route connections only checks paths against the visible step bounds without moving or resizing steps. A blocked socket is flagged and the operation leaves the layout unchanged. The editor also checks saved curves when the visible geometry changes. A temporary detour does not modify the saved workflow. Snap to grid aligns any dragged edge or corner to the 20-unit board grid.

## Data connections in CI Workflow 0.1.57

Connect Data once between processing cards. The editor picks a compatible typed route.
Green marks the image, purple the objects and blue the measurement columns. Hover
over the wire, dots or socket, or select a step in Inspect. Gold Results connections
carry report files separately. Run counts describe the image entries at that step
and can include earlier objects. Do not add counts from branches sharing one image.
Older files and MCP keep their IMAGES, OBJECTS, MEASUREMENTS and RESULTS links.
Multiple data links between the same two steps display as one. Disconnecting it
removes those links together. Undo restores the previous connections and routes.

## Editor layout in CI Workflow 0.1.56

Snap to grid starts on in 0.1.59. Loading preserves saved positions. Toggle it off and on to align all card origins
to a 20-unit grid. Card placement and dragging use the same grid at every zoom level.
The plus button and mouse wheel zoom up to 300%. Click the percentage to reset to 100%.
Choose Auto Arrange → Route connections only to replace bends around the existing cards.
This preserves positions, sizes, groups and links. If a port is blocked by an overlapping
card, move the card and retry. Undo restores the previous routing.

Run `node --test arrange.test.mjs` in `web` to check preview sizing, branch placement and
routing in both layouts. The desktop smoke test checks the dialog, saved points and fresh runs.

## Multiple distances in CI Workflow 0.1.55

In Extra Measurements, enable **Distance to a class or annotation**. Choose each
source, target and method and enter a distinct measurement name without units.
Click **Add distance** for a second column. All rules share one image load and save.
Existing steps with one distance still work. For a full-resolution measurement
of classified regions, use CI Pixel Classifier 0.3.6 or later.

## Output previews in CI Workflow 0.1.54

Toggle the eye on **Save Results** to review the PNG plots and images that
were actually saved. Use the arrows to browse results from connected analyses.
A text summary appears when there is no saved PNG, including PDF-only runs.
Reopening a dated run uses its own saved files. The **Export** eye shows the
routed input image. When the source is no longer available, a saved export
summary can still show the number of entries. These previews do not change
the export selection or keep temporary images in the project.

## Editor icons in CI Workflow 0.1.53

The toolbar uses vector graphics for New, Open, Recent, AI Help and other actions.
In narrow windows, hover over a button for its label. The palette, graph and
inspection tabs use embedded SVG icons, including when a display changes scale.
Use CI Analysis 0.5.18 or later for workflows that import GroovyResults.

## Reports and time series in CI Workflow 0.1.47

Use the following steps to replace common analysis scripts. See the [workflow guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-reference) for connections, examples and prerequisites.

- **CI Drift Correction** requires the [separate extension](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-drift-correction). Use a stationary reference channel before segmentation. Choose XY or XYZ, inspect drift.csv and exclude zero-filled edges from quantitative comparisons. Leave `keepOutputInProject` false unless the user requests retention.
- **Measure Frames** accepts Images. Set one raw threshold or one per channel. Configure Z handling, a time unit and optional strictly increasing frame times. Select Annotations and the Frame measurements class downstream. Use Interactive Analysis for time plots and autocorrelation.
- **Compare Segmentations** accepts exactly two Objects connections from distinct steps on the same images. It caches the objects at each output during the run, matches each object at most once and reports overlap, missed objects and split or merge candidates. Treat the first source as a reference only if its labels have been validated. Analysis-only replay cannot reconstruct the snapshots.
- **Plate Analysis** and **Track Analysis** require CI Analysis 0.5.16 or later. Connect per-object Measurements with well IDs for a plate report. For trajectories, provide Results from one CI Trackastra step and optionally CI Confluence Results. Connect Measurements for shape or signal. Use Save Results for report files.
- With Interactive Analysis, choose SuperPlot for experiments with known independent replicates. The sample size is the number of biological replicates per condition. Never infer independence from image or field counts.

Use the chevron in the header to collapse the editor. Results can reopen saved outputs during layout edits. A changed workflow must be run again to refresh those results. Dense previews plot all matching objects on the first Z and T plane. Send to OMERO can be bypassed to demonstrate an export branch without contacting a server.

## Assign detections without scripts

Connect one image source to two CI DL Segmentation steps. Produce cells with one and detections with the other. Connect both Objects outputs to Extra Measurements and enable **Assign detections to cells or other objects**. Select the detection and target step IDs, choose a region, assignment rule, prefix and minimum count. Optional filters match exact classes. Leave other measurement families off if you only need assignments.

Extra Measurements writes measurements to objects. Connect its Measurements output to Interactive Analysis (CI Analysis 0.5.13 or later). Choose **Objects meeting threshold** grouped by image group or **Plate heatmap · positive objects (%)** for HCS wells. Use the prefix followed by `: Positive`. The Results button on the analysis step opens plots and tables. [Measurement definitions](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/measurements.html#assignment)

## Saved project selections

A desktop workflow can include an ordered `projectImages` list in the Project images settings. Each item has string fields `id` and `name`. CI Workflow restores all entries when opening that workflow in the same project. If an entry no longer matches, use Choose images and save the workflow again. Workflows without this list still use the current image. Headless runs and MCP calls use their explicit inputs.

## Editor shortcuts

The workflow name is next to the title. Ctrl-click two or more processing steps and choose Group (Ctrl+G). Expand to edit individual steps. Insert copies a group from the current graph or another saved workflow in the same project. Sources stay outside groups. Connections, settings and layout are saved in the workflow JSON. Grouping does not change execution order.

New HCS Plate cards start with **Keep fields in project** off. Plate-only workflows store field references and object data separately in `ci-workflows/<workflow>/fields/project.qpproj`. Source pixels stay in place. The main project list remains unchanged. This option applies to all processing in that workflow, including derived entries and project resources. Open the field project separately to inspect the saved objects. Do not edit it concurrently during a run. Enable the option on every plate to use the main project. The option never migrates or removes existing entries. Mixing project and plate sources requires the main project. Connect Images and the measured Objects branch to HCS Plate Quality to check acquisition and object coverage. The quality report is available through Results when you reopen a workflow or a saved run. CI Analysis cards can page through explicit image outputs as well as plots.

Open **Runs** to inspect the saved graph and archived plots for a specific timestamp. Sizes are calculated in the background from the file lengths in each run directory, including subfolders. **Manage runs…** lets you sort by size and check multiple runs. Review the selected total, choose **Delete selected…** and confirm the timestamps and any linked project images. Cancel keeps the files and project entries. Folder totals exclude data stored elsewhere and can differ from the actual space reclaimed on disk. Use **Current workflow** to return or **Save As** to start a copy. **Delete run** removes that snapshot and its output directory after confirmation. If the current project references images in that folder, check the list before choosing **Delete run and images**. Those entries and their saved QuPath data are removed too. Files outside the folder are retained. Other projects cannot be checked.

Check any cleanup, script or export settings before you run. Use the preview arrows or type an image number to navigate linked image cards. Live follows the active step and the corresponding Project images entry. Every run starts with empty output previews. Measurements and Extra Measurements show a per-image table of finite object counts and means. Positive and Assigned flags appear as percentages. Segmentation cards show the selected channel for single-channel steps and draw only detections from that step. A batch plot summarizes the full selection. Use the chart arrows independently of image previews. Drag any edge or corner to enlarge a card. Double-click to reset. Drag a small diamond at either end of a connection to a compatible port. Drop the diamond on empty canvas to disconnect or press Escape to cancel. Using the round output socket adds another connection. Pull the hollow dot on a wire to place a routing point and double-click a solid point to remove it. Undo and Redo track 60 graph edits. They do not reverse operations on images or files.

**Auto Arrange** can stack short sequences and parallel branches in columns or wrap rows to fit the window. Choose a column limit and spacing. Size cards by preview gives image previews at least 320 pixels of width and preserves larger previews. Unchecked previews use minimum card size. Turn on Group related steps only if you want to create additional groups. Existing groups are preserved. Arrangement replaces routing points and adds bends around intervening cards. Undo restores one complete layout.

**Run workflow** processes the selected sources afresh, including any configured input cleanup. Inspect → Test to here runs a limited test on a copy. Run analysis only is available for supported reports with matching inputs.

Run `tools/Test-Editor.groovy` with the QuPath script CLI, the installed extension, a separate diagnostics preferences profile and Standalone environment variables. It creates a temporary project and synthetic image and checks grouping, preview, routing and history.

## Compact OME-Zarr storage

With the Standalone Python environment, CI Workflow 0.1.23 finalizes new image and
label stores with [ngff-zarr](https://github.com/fideus-labs/ngff-zarr). Install
`ngff-zarr==0.38.0` with `numpy==2.0.2`, `zarr==3.1.5` and `ome-zarr==0.18.0`
in the interpreter selected by `QUPATH_FULL_PYTHON` (otherwise python on PATH).
QuPath reads OME-Zarr 0.4 with Zarr v2 arrays, Blosc compression and flat
chunk keys. Each time point is separate. A 2008 × 2008 image normally uses
one chunk per time point including channels and Z, up to 64 MiB uncompressed.
Larger images use bounded XY tiles. The processing tile size stays independent.

Finalization is a streaming second pass over one store at a time. Allow temporary
space for one additional store. A failed conversion keeps the native output.
Check ngff-storage.log in the step folder. A custom script's own files and
pre-existing project data are left alone.

To compact an existing 0.4 image or plate into a **new** directory:

```sh
python tools/compact_ngff.py source.ome.zarr compact.ome.zarr --verify
python tools/compact_ngff.py image.ome.zarr import.ome.zarr --verify --omero
```

The script processes fields and labels individually. It retains existing
metadata and trims excessive levels. HCS plates and workflow outputs downstream of HCS Plate use Blosc Zstandard
level 3. For individual fields use --hcs. A typical 2008 px field has four
resolutions down to 251 px. Existing levels take priority. Missing levels
use 2 x 2 XY averaging with replicated odd edges until the longest side
is at most 256 px or four levels are present. Labels retain full resolution.
Standalone images use LZ4. OMERO thumbnail generation is a separate importer
feature and is not installed with this JAR.
Keep all source resolutions with --keep-levels. Use --nested for consumers
requiring slash-separated keys. The optional --omero wrapper is for one image
with OME/METADATA.ome.xml and uses bioformats2raw layout 3. It improves optical
metadata import on the tested BIOMERO stack. Keep the complete directory in place
while OMERO references it. ZIP is for transport only.

### OME-Zarr acquisition metadata

Image Preparation, CI Spectral Unmixing and Export retain supported optical fields from an identifiable OME source. Channel selection and reordering also remap wavelengths and pinhole values. The writer owns pixel type, calibration and output dimensions after cropping and projection. CI Denoise 0.4.2 handles its own optical fields. Use the ci-deconvolve 3.1.2 Python wheel for CI Deconvolve to keep immersion and sample RI separate and preserve channel names and time intervals in time series. The workflow retains exact calibrated time coordinates in `ci-timepoints.json` when available. Label images retain their own label channels. Metadata issues are logged without interrupting processing.

### CI Deconvolve metadata

With CI Deconvolve 0.4.9 or later, Settings reads the selected project images even before upstream processing. Source preview identifies these provisional values. An HCS source previews one example field. Metadata warnings and missing fields use recorded fallbacks during workflow execution. Check the actual per-image values in `metadata-report.json`. [Metadata guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#deconvolution-metadata)

[QuPath CI catalog and documentation](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/)

Open **Extensions → CI Workflow → Open Workflow…** with a local project.
On the **Project images** block, choose one or more images in QuPath's
two-list selector. Move the images to process to the right-hand list.
Enable **Delete all detections**, **Delete all annotations**, or both to
clear those objects at the beginning of each run. **Save step** updates the
input step in the editor. **Save** stores the options with the workflow.
They apply to the selected images whenever the workflow runs. Save any
selected open images with pending edits before running it.

Local MCP can start a workflow on one project image. Use **Run workflow**
in QuPath for a selection of multiple images.

New workflows are **Untitled** until the first **Save** asks for a filename.
Use **Save As…** to save under another name. **Recent** lists workflows opened,
saved or run in the current project. Its history
is stored per QuPath user profile. Closing a workflow with edits offers Save,
Discard and Cancel.

In **Project images → Choose images**, select one or more images in the right list and enter a group such as Control. Click **Assign group**, then **Save step**. Use **Clear group** to remove a label. A project image has one group shared across workflows. The group is saved as project entry metadata. Runs copy it to generated images and add **Image group** to the annotation and detection tables. Use CI Analysis 0.5.9 or later for image group filters and plotting.

Drag a step from the right-hand palette onto the canvas, or click a palette
item to add it. Drag a step by its header, or click **Auto Arrange** to place
steps in dependency order across the available canvas width. Connect matching sockets by dragging
or by selecting an output and then an input. The sockets distinguish images,
annotations and detections, measurements, and script results. Use **Settings** on the block
to open the full window of that extension in workflow mode. Its primary action
saves the step configuration. The step header also allows bypassing a processing
step or removing it after confirmation. A bypassed step is grey. Only its highlighted
bypass control remains active on the card. Enable the step to edit it again.
Ctrl-click at least two processing steps to show Group in the bottom bar.
Insert sits beside the step search. Remove a connection with its × button.

Red marks show missing inputs or unavailable outputs. Amber marks flag unusual
ordering, such as exporting a new denoised image after creating objects. Enable
segmentation shape and intensity measurements before linking the results to
Analysis. Connections in existing workflow JSON without a port retain their
image type except for old links from Segmentation to Analysis, which open as measurement links. For subsequent image processing, branch from the preceding image-producing step. Save the graph to ci-workflows/<name>.json beside the QuPath project.

Run processes the complete input set at each step. Image sets flow along
connections. A step with multiple incoming connections receives their union
by project entry ID. Analysis writes script results to its Results socket. On multiple images it runs
one Python or R script with the combined annotation and/or detection tables. The
tables include the project image name and ID. Single-image runs also support
image overlays.
Two segmentation steps can feed the same Analysis measurement port. QuPath saves
both sets of objects to the project hierarchy. Analysis reads the entry once and
adds the CI Workflow step identifier to workflow-generated rows.

| Step | Input | Output |
| --- | --- | --- |
| Project images | Project selection | Image set |
| Image Quality Check | Image set | The accepted images and a per-image JSON report |
| Image Preparation | Image set or annotated project entries | New OME-Zarr project entries |
| Calibration | Image set | The same project entries with saved X/Y calibration and optional Z spacing and frame interval |
| CI Denoise | Image set | Denoised project entries |
| CI Deconvolve | Image set | Deconvolved project entries |
| CI Spectral Unmixing | Image set with compatible fluorescence channels | Unmixed project entries and JSON reports |
| CI DL Segmentation | Image set | Objects and measurements associated with the project entries |
| Interactive Analysis | Images, objects, or measurements | PNG and SVG plots through Results. Install CI Analysis 0.5.8 or later for the released step. Run once with empty settings to prepare measurements, then open Settings to design the chart using that run's images. Settings also shows the last archived plots and tables. Generate plot previews edits to the selected plot. **Run analysis only** reuses those inputs and runs the configured Interactive Analysis steps and their connected Save Results steps. |
| CI Pixel Classifier | Image set and a trained classifier saved in the project | The same images, new annotations or detections, and optional shape and intensity measurements |
| CI Object Classifier | Image set or objects/measurements, plus a native project classifier | The same objects with updated classifications and a JSON report |
| Measurements | Images, objects, or measurements | Choose shape features, intensity features or both. Applies to annotations and detections, including cells, at full resolution across all channels. |
| Extra Measurements | Images, objects, or measurements | Add mask geometry, intensity distributions, overlaps, spatial neighbors, colocalization or class distances to QuPath measurement tables. |
| Filter and Label Objects | Images, objects, or measurements | Existing objects labelled or removed using class, value and location rules |
| QuPath Script | Images, objects, or measurements | The same project entries after native Groovy updates |
| CI Confluence | Images, with optional annotations and detections | The same images, field and well tables, and an interactive report |
| CI Analysis | Images with measurements or connected Results tables | Script results and a CI Analysis run archive |
| Save Results | Results from one or more analysis or confluence steps | Text, tables, plots and images, plus an optional single PDF report |
| Send to OMERO | Results from CI Analysis | PNG/SVG plots, CSV tables and console logs attached to an OMERO plate or dataset |
| Export | Image set or objects/measurements | OME-Zarr images and instance-label masks, CSV tables and run summaries |

### Measurements and graph navigation

Use the mouse wheel or zoom controls to move between 10% and 300%. Use Space-drag or the middle mouse button to pan, click **Fit** to see the graph, or click the percentage for 100%. At lower zoom levels, hover over a step for its name. The two-column palette groups steps by color in processing order. Each group starts on a new row, from inputs through preparation, segmentation and classification, measurements, scripting, analysis, and export. Port colors identify the data carried by each connection.

**Measurements** runs QuPath’s shape and intensity features on the existing objects. Each cell has whole-cell, nucleus and cytoplasm intensity measurements where available. Older per-channel settings now measure all channels at full resolution.

**Extra Measurements** uses the [CI Segmentation measurement definitions](https://github.com/Cellular-Imaging-Amsterdam-UMC/cisegmentation/blob/20294a1214cf66995af84404e49614f655eb1e69/docs/measurements.md) on 2D QuPath area and point ROIs. It uses Python with NumPy, SciPy and scikit-image, available in Standalone Full. Set `QUPATH_FULL_PYTHON` or make `python` available on PATH. Numeric columns beginning with `Extra:` are available in filters, classifiers, analyses and exports.

- Shape includes zero-based mask coordinates, exclusive upper bounds, convex and filled area, equivalent diameter, ellipse axes, aspect ratio, eccentricity, extent, orientation, Euler number and Crofton perimeter. XY lengths use the mean pixel size. Areas use the product of X and Y pixel sizes.
- Intensity includes count, sum, MAD, P10, P25, P75, P90 and population CV per channel. Shape, intensity and colocalization include nuclear and cytoplasmic regions when available.
- Colocalization computes Pearson correlation and both directional Manders coefficients for all channel pairs using sampled Otsu thresholds per time point. Undefined values are left blank.
- Spatial neighbors require calibrated XY sizes. Nearest distance, radius counts, touching neighbors and shared boundary length use objects of the same type on each Z/T plane. Object overlaps summarize the largest cross-type overlap and count assigned spots. Each spot is assigned to the largest overlap per target type. The object, nearest-neighbor and overlap target indices refer to the current image and measurement run.
- **Distance to a class or annotation** provides the previous Spatial Measurements options, including signed distance. Saved distance steps retain their settings. This option alone runs entirely in QuPath.

### QuPath Script

Use **QuPath Script** to edit the routed images' objects and measurements.
Paste a script into **Settings** or import a `.groovy` file. The workflow
runs it once per image with QuPath's native scripting context and saves the
image data after success. The step's run folder includes the source and
`script.log`. The Local MCP tools expose the step as `GROOVY` and provide
its contract through `ci_read_skill` with `qupath-ci-groovy`.

**Image Quality Check** can require finite positive X/Y calibration in µm and
exact channel names. Saturation checking counts all finite native pixels at or above a specified intensity per required channel (all channels if none are listed). By default a tiled scan covers every Z and time plane. Quick sampling uses at most sixteen 32 × 32 patches on up to four Z planes and three frames. This faster option may miss local clipping. The integer pixel type maximum is the
default. Set a ceiling for floating-point images or images such as 12-bit data
stored in a 16-bit container. Set failures to continue, skip the image, or
stop the run. A branch receiving no images is skipped.

**Image Preparation** can select and reorder named channels, project Z
independently for each time point, or create one rectangular crop per
matching area annotation. The crop uses the annotation bounds on all Z planes
and time points. New OME-Zarr entries contain the prepared pixels and their
spatial calibration. The QuPath entries retain calibrated time values when
available. The original objects and measurements stay with the source entry. A crop class is optional and matches the full class name.

**CI Object Classifier** uses the selected QuPath project classifier with its
native object and measurement requirements. **Export** uses the same exporter
as CI Analysis and writes into the step's workflow run directory. In workflows,
new image outputs use OME-Zarr. Calibration, image checks and classifiers that
update objects keep the existing project image references.

Workflow **Export** offers independent choices for images, annotation labels,
detection labels, annotation CSV and detection CSV. Selected labels use
integer instance IDs with an ID-to-QuPath-object CSV index. They are stored in
the image's OME-Zarr labels group when pixels are exported, or as separate
label stores for a labels-only export.

CI Tools Compare is an interactive viewer. An image-producing CI Tools
operation can later use the same workflow adapter contract. The graph runs
prediction and application, while classifier and segmentation training remain
available in their original workspaces.

After an Analysis step produces text or artifacts, **Results** opens its **Script Results**
window with the same Text, Tables, Plots and Images tabs and export controls as CI Analysis.
Closing CI Workflow closes the settings and results windows owned by it.
The normal window size is saved in the active QuPath preferences profile.

Connect **CI Analysis → Results** to **Save Results** to create shareable files.
One Save Results step can collect several Analysis steps. Each source gets its
own subfolder containing its complete console text, CSV tables, plots, SVGs,
and images, grouped by type. Select which loose files to keep and,
separately, which sections to include in a combined PDF in the node settings.
For wide tables, the PDF repeats the row number in each column group. The PDF
option uses ReportLab in the Python environment selected in CI Analysis. The
loose files are written first and remain available if PDF rendering fails.

The footer shows overall progress. Active blocks show progress and an ETA
once there is enough information to estimate time across multiple images.
New runs are stored under `<project>/ci-workflows/<workflow name>/runs/<date-time>/`.
**Keep images in project** starts off for new Image Preparation, CI Denoise,
CI Deconvolve and CI Spectral Unmixing steps. Enable it to keep new entries
in the project after a successful run. CI Workflow 0.1.38 applies these defaults
to the starter workflow, palette and new MCP steps. Existing files retain their
settings, including the implicit on setting of older files. Downstream
steps can use those entries during the run, and the image files stay in
the run folder. Cleanup also runs after a failure or a stop. An open
temporary image with unsaved edits is retained and reported.
The Save Results node writes into its step folder under `results/`.
Stopping a run preserves
the outputs already saved. A step failure stops the run, shows its error in the status, and writes the trace to error.txt in the run folder. Check any configured deletion options before starting a full run.

### Results in a workflow

Open **Results** on the step whose output you want to inspect. Interactive Analysis, CI Trackastra and Compare Segmentations identify the source in both the title bar and heading. Only a scripted CI Analysis run opens **Script Results**. Plate Analysis and Track Analysis keep their own report viewers.

For object counts over time, connect the detector, filter or tracker **Measurements** output to Interactive Analysis and select **Time series → Object count**. For pixel intensities or thresholded areas and volumes over time, use **Measure Frames** directly on **Images**. It works even without detected objects or tracks.

## Export animated workflow

### Comparing more than one input

Use **Include other project images by group** to make the source view interactive. It is off by default. Choose a cap per group and an additional image size. The starting image always occupies one slot in its group. The presentation includes the image names, group labels and available replicate IDs. For older runs the project can supply current labels. Use Images to change the selected example. The report remains the original run-wide result.

The animated graph highlights connected ports by data type. Select a branch in the inputs view to return to its source. Use Split view on compatible image steps. A recorded drift CSV supplies the XY trace and the Z offset at each displayed frame.

With **Data charts and table excerpts** enabled, the viewer can replay measurements, group comparisons, histograms, time series, plate responses, segmentation matches and SuperPlot aggregation. Select a metric to inspect it. These views use recorded values and supplement the saved plots. A SuperPlot goes from field observations through technical and biological means to condition means. Its n counts independent replicates. The image picker never recomputes these summaries.

### Save and play

After a normal run, choose **Runs → Export animated workflow…**. Select the timestamp and one image or field. Search by plate, well, field or image name. **Use image description** copies the current project description to Credits. Check it before sharing. Choose the longest side and the maximum number of frames. Review the suggested pseudocode for each script, one instruction per line. Clear it to omit that explanation. This changes only the presentation.

Open the HTML file in a current desktop browser. It contains all media. Play, pause with Space, step with the arrow keys, scrub, select a node or jump directly to a result. Use the small arrows on a series to inspect individual sampled frames. Full screen and Large view help with projection. The original scripts never run in the player.

* New successful runs record the input routing, relative generated-image paths and available object layers in `animation.zip`. Closing previews has no effect on recording. Source pixels and generated images remain in their normal locations. Keep them available until export. The HTML remains independent afterwards.
* CI Workflow 0.1.50 records a compact overlay for each processed field and object step, independent of the number of earlier fields. **Export animated workflow** shows how many overlays are stored. The previous 128 MiB quota is gone. Coordinates use the same display precision as before. Identical paths within a field can be reused across steps while each step retains its own colours, positions, classes and summary measurements. A temporary file supports outline lookup during recording and is removed when recording ends.
* Use 0.1.50 or newer to export version 2 recordings. Earlier archives remain readable. For a legacy run, missing overlays may come from current project objects and are marked in the presentation. New recordings never silently substitute current objects for missing snapshots. For a complete historical record, rerun with the original inputs and settings.
* These are presentation layers. Dense fields and complex shapes can use markers or a sample of the objects. Keep the QuPath project for scientific measurements. The HTML media limit remains separate from recording.
* Time series are sampled across the recording. The player displays a middle optical section of a time volume, or a Z sequence for a static stack. The watershed detector operates on the first plane. Display ranges are visual aids. Original measurements stay in the project.
* Plots, movies and table excerpts can describe the entire batch. They are labelled separately from the selected input. Disable those options if needed. Inspect image names, labels, table contents, credits and plots for sensitive data. This export does not anonymise research data. The media budget is 110 MB before Base64 encoding.
* Suggested pseudocode uses local pattern matching. Review conditional logic, names and assumptions against the actual script. A script with no recognised operations gets a generic outline. No external model is contacted.

The default longest side is 1440 pixels. Smaller input frames keep their native dimensions. **Plate overview and template** adds two opening scenes for an HCS field. The first uses one representative thumbnail per recorded well of that plate and replicate. The second shows the saved condition codes. Hover to inspect a well or select it to play its image steps. The amber outline and the Plate button identify the active well. Return to the map with that button. **Fields per well** appears when at least one well contains multiple recorded fields. Leave **1 · Compact** selected for one field per well. Choose a cap or **All** to embed additional fields. The dialog shows how many fields will be included. The starting field always takes a slot. Remaining slots follow the recorded order within the same plate and replicate. Clear **Plate overview and template** to export only the starting field and omit both maps.

Select a well on either map. With multiple exported fields, choose a thumbnail to start that field. Use the **Field** button to switch within a well and the **Plate** button to return. The run-wide plots and table excerpts are shared. Choosing a field never reruns the analysis.

**Estimated HTML** updates in the background when you change the input, resolution, frame limit, fields or included results. The estimate uses the actual HTML player, encoded image samples, overlays and shared results. Heterogeneous fields and long series can change the final size. The status shows the actual file size after saving.

**Additional images (px)** controls the longest side of every included field except the starting one, including other wells with one recording. Choose **Automatic** to adapt to the available space, or choose a limit between 256 and 2048 pixels. The exporter never upscales smaller fields. A fixed size preserves the selected resolution and frame limits. If the media exceed the 110 MB budget before outer Base64 encoding, choose a smaller size, fewer fields or Automatic. The final HTML can be larger than the media budget.

The browser decodes one compressed field sequence at a time. Use a current browser with gzip DecompressionStream support. Additional fields increase the HTML size and export time. CI Workflow 0.1.51 preserves all recorded display contours in the offline HTML, including additional plate fields and grouped images. Automatic resolution may reduce preview pixels or sample fewer frames. It does not replace saved paths with markers. Each extra image has an independent compressed packet and can reuse matching paths across layers. The player decodes a single packet when you choose the image. An archive that contains only marker positions cannot supply missing outlines. The HTML media budget still applies. If a selection cannot fit, use fewer fields or images or lower the resolution. Re-export an earlier run to use the new player. Review About this run for warnings. Unrecorded wells do not have a play action. Check the content of all included fields before sharing.

Use `tools/test_animation_player.py` with Playwright and exported HTML files to check starting at zero, switching fields, shared result identity and replay. The regression test in `tools/AnimationTest.java` uses an isolated two-image project. Compile with the QuPath libraries and CI Workflow JAR and run with assertions enabled to check selection, cancellation, safe serialization and earlier run support.

## Export for Bilayers / BIOMERO

CI Workflow 0.1.52 can package the current graph for the [Bilayers launcher](https://github.com/Cellular-Imaging-Amsterdam-UMC/bilayers_QuPath_CI_Workflow).

1. Choose **Project images** for multiple individual OME-Zarr inputs, or **HCS Plate** for one plate. Only one source is allowed. Resolve connection errors and remove or bypass **Send to OMERO**. BIOMERO handles result import.
2. Connect **Export** for final OME-Zarr pixels, labels or measurement tables. Use an analysis step for plots or tables. Connect **Save Results** to choose its outputs. Send each processing branch to a separate Export step when it produces a different image of the same field.
3. Click **Bilayers…** next to **Save As**. Choose **Use every acquired well on the new plate** to discard a saved well selection and template. Otherwise use a plate with the matching layout. **Use models installed on the worker** replaces local paths inside `QUPATH_BASE/models` with relative references. Select it only if the cluster has the same files at the same relative paths. Larger models can add gigabytes to a bundle.
4. Save to a **new** `.ciworkflow.zip` file. Pass it to the launcher with the inputs. Choose the optional offline animation in Bilayers. For plates it requests all processed fields. Display resolution and frame sampling adapt to the existing media budget while retaining stored contours. A replay exceeding the limit reports an error.

The export uses a copy of the current editor graph, including pending graph changes. It leaves local settings, saved runs, images and classifiers unchanged. The bundle excludes image pixels, project image choices, manual per-image SuperPlot overrides, local runtime paths and plate locations. Provide new grouping and replicate metadata on the actual inputs when needed. The worker always disables field and image retention. Working data exists in the launcher's temporary project until result collection and cleanup.

### Make a bundle from the command line

Use a trusted workflow definition and native classifier directory. The optional project directory defaults to the parent of `ci-workflows` or the definition's directory. Resolve relative model paths beside the definition.

```sh
java -cp '/opt/QuPath/app/*:/opt/ci-extensions/*' \
  qupath.ext.ciworkflow.WorkflowBundle \
  'project/ci-workflows/My analysis.json' analysis.ciworkflow.zip project
```

Append `--all-wells` or `--worker-models` for the two optional policies. The ZIP contains `workflow.json`, bundled model assets under `assets/<step>/`, project classifiers under `classifiers/` and `manifest.json`. Manifest format `qupath-ci-workflow` version 1 records the input mode, presence of user code, byte counts and SHA-256 checksums. Bare model identifiers still need the corresponding extension preset on the worker. Ensure any weights or classifiers you distribute permit redistribution.

Review the workflow, scripts, external model files and classifiers before sharing. User code is included verbatim and may contain private data or secrets. Checksums only verify file integrity. Use the launcher for archive validation, staging and input binding. Run only trusted models and scripts in isolated jobs. Do not allow arbitrary uploads to execute scripts on a shared worker.

## Headless workflow

The same engine can run on a local OME-Zarr input directory without starting
JavaFX. Use QuPath 0.7, JDK 25, the workflow-aware CI extension JARs and the
Python/model environment required by the configured steps. The project
directory must be empty or new.

```sh
java -Djava.awt.headless=true --enable-native-access=ALL-UNNAMED \
  -cp '/opt/QuPath/app/*:/opt/ci-extensions/*' \
  qupath.ext.ciworkflow.HeadlessWorkflow graph.json /work/project input.ome.zarr
```

On Windows use a semicolon between the classpath entries. Pass further input
stores as additional arguments. The runner writes run-summary.json in the run
directory and returns a nonzero exit code for a failed workflow. Set
QUPATH_FULL_PYTHON for the worker interpreter. Model files referenced by
relative path are resolved beside the graph where present. Native JSON
classifiers can be supplied under classifiers/pixel_classifiers or
classifiers/object_classifiers beside the graph. When the image server supplies
generic channel names, matching NGFF omero.channels metadata restores channel
labels and colors. Native RGB channels are left unchanged.

For launcher integration, set `QUPATH_CI_BILAYERS=1` and provide an empty scratch
directory. The launcher binds the single HCS plate to `settings.platePath` and
expands all-well selections using acquired well IDs before starting Java.
Pass individual images as positional arguments instead for **Project images**.
Use `QUPATH_CI_STATUS` for the absolute status JSON filename, including on failure.
A successful status has `state=Finished`, an `output` folder, ordered `sources`
and an `exports` mapping from Export step IDs to ordered rows. Each row has an
entry ID, image name, original source ID, well and relative field path. The
launcher uses these to reconstruct the selected plate layout.

Set `QUPATH_CI_ANIMATION` to an absolute HTML path outside the run directory to
request a replay. Omit it to skip overlay and replay generation in worker mode.
User-authored CI Analysis and QuPath Script steps require explicit trust via
`QUPATH_CI_ALLOW_SCRIPTS=1`. Standard desktop workflows do not require these
worker flags. A plain Java headless run writes a complete scratch project.
The launcher promotes final outputs and removes the scratch project.

Run `python tools/test_bilayers.py "<app-and-extension-classpath>"` with
JDK 25 on PATH and the Standalone Python environment to test portable export,
denied scripts, named channels, labels, HCS field mapping and offline replay.

## HCS plates

Incucyte fields retain their acquisition time coordinates. Image Preparation keeps T when cropping, selecting channels and projecting Z. Its OME-Zarr exports include `ci-timepoints.json` for exact coordinates, including irregular intervals. Times are restored in QuPath projects and by headless CI Workflow. The denoise, deconvolve and unmix workflow adapters preserve source times on corresponding project outputs. Use each object's T coordinate when combining longitudinal measurements.

Install CI HCS to use **HCS Plate** as a source. The step editor lets you apply a single plate map or CSV template to replicate plates with matching dimensions. Connect **Images** to processing steps. **Import segmentation labels as QuPath objects** enables an **Objects** output for fields with cell masks or other available labels. The source skips unavailable plates, wells and fields, lists them in `hcs-input.json` and keeps the replicate number on each registered image. For a plate-only graph, remove the **Project images** source. Start the run in the QuPath dialog after checking the well selection. A local headless run can use the saved plate locations with no image arguments when the graph uses **HCS Plate** alone.

Use **HCS Plate Quality** to check focus, intensity and clipping before segmentation. Connect **Annotations & detections** for cell counts and morphology. **Results** opens the well heatmap, row and column plots and the text summary. The step forwards the incoming HCS fields and stores field, well and gradient CSV tables.

## Local MCP

Install the separate [CI MCP Server](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-mcp-server)
extension. The workflow window activates its tools for the current local
project. Its **Local MCP…** button opens the shared server controls and
client setup command. Available tools list project image IDs, inspect and save
workflow JSON, validate connections, run a saved workflow, report progress and stop a run.
**AI Help** provides the setup command, a copyable prompt and the workflow skill.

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

### Watershed Cell Detection

Connect Images to this built-in step and open Settings on a representative image. The native QuPath detector uses the controls and units appropriate to that image. Check stain vectors or the fluorescence channel, resolution, thresholds and cell expansion. The step creates a whole-image annotation and cell objects on the first Z plane and first time point. Use a projection first if needed. Leave Make measurements enabled to connect Measurements. Existing objects are preserved by default, so repeat runs can add duplicates.

### Editing large steps

Drag an edge or corner to see a size outline. Release to redraw the preview or press Escape to cancel. Closing an edited workflow offers Save, Discard and Cancel inside the editor. Open and Save As use the same project-local workflow folder as before.

### Time series

Connect the Objects output of CI DL Segmentation to CI Trackastra. Use a Z projection for stacks before segmentation. Connect Measurements to Interactive Analysis for counts, speed and shape over time. Connect Results to CI Analysis to reuse tracking tables and GIFs. Use CI Analysis 0.5.14+ for movie support.

## Workflow check and image selection

Click the status beside the zoom controls. The checklist distinguishes invalid connections, required settings and review notes. Select an entry to locate its card. A dashed socket indicates an inactive output. Configure the associated step or restore the matching input. Bypass forwards only the corresponding input type, even if several branches feed different ports. A valid graph does not guarantee that files, models or credentials are available.

Enable **Remember these images in the saved workflow** in Choose images to persist the ordered project selection. This is optional. If an ID or name changes, choose the images again. MCP and headless runs continue to use their explicit input arguments.

## Integration tests

* Compile tools/ConnectionMatrix.java with JDK 25 and run qupath.ext.ciworkflow.ConnectionMatrix with the catalog data/workflow-steps.json path and a destination CSV. Include the QuPath app, CI JARs and OMERO dependencies on the classpath. This tests static compatibility, legacy conversion, runtime method signatures, cycles, conditional outputs, fan-in, bypass and idle state transfers.
* For tools/Test-Dialogs.groovy, create a temporary CI_WORKFLOW_TEST folder, generate two.ome.tif there with tools/fixture.py and set CI_WORKFLOW_USER_PATH to the QuPath user folder containing extensions. Use a disposable QuPath profile. The script captures each workflow settings dialog on synthetic data and checks ownership, icons, save and cancel controls.
* Run tools/Test-Standalone.ps1 -Installed for the installed desktop and MCP tests, tools/Test-Editor.groovy for canvas interactions, and tools/Test-Headless.ps1 for the OME-Zarr pipeline.

## Inspect, check and test

The right panel switches between Steps, Inspect, Check and Test. Click a step heading to inspect it. Click a neighbour to follow a link. Use Settings for the native editor. Ctrl-click two or more processing steps to show Group on the canvas. Insert is beside the step search.

**Check inputs** reads the selected saved entries on a background worker. It validates configured resources, image dimensions, spacing, time, channels, supported classifier references and relevant measurement names. A configured quality check can also inspect saturation on the source. Image output estimates include selected label layers and exclude scratch files, compression, pyramids and model memory. HCS checks sample one readable field per selected well. Run Plate Quality for the full check. An upstream step can generate a currently missing measurement. Model execution, server access and GPU capacity still require a test.

**Test** runs eligible steps for one image or one selected well in a temporary project. Choose a full image, central crop, custom XY rectangle or selected area bounds, plus an inclusive one-based frame interval. Only fully enclosed objects are copied into crops. A well includes its selected fields and replicates. The native HCS quality step can still scan the source plate. Use Test to here to limit processing to the selected card and its ancestors. Each intermediate result stays in the test project. Click a thumbnail to compare it to the input. Save or copy results you want to keep before clearing or replacing the test, changing project or closing the editor.

Test never invokes Send to OMERO. By default it skips Groovy and CI Analysis scripts and their dependent steps. Only enable scripts you have reviewed. They run with normal user permissions and can access files outside the temporary project. Test is not an operating-system sandbox. Normal runs continue to use the project and its cleanup settings.

For a reproducible offline regression, compile tools/TrialTest.java on the QuPath and extension classpath, then run with assertions enabled and a two-channel OME-TIFF generated by tools/fixture.py.

## Workflow review in 0.1.45

Select a step heading to inspect counts, branch differences and time by phase. A step reports only phases it can time separately. Processing includes other work inside its adapter. The run stores step-statistics.json. The workflow_status response includes metrics. Use Inspect → Estimate export for expected image stores, label layers, tables and approximate uncompressed volume. The estimate uses the source dimensions before crops and 4 bytes per pixel or label. Table sizes that depend on new objects remain unknown.

Check inputs before a run. CI HCS 0.1.21 adds per-well field counts including replicates. The estimate uses one example per selected well. Check inputs also identifies missing channels on derived images, unsupported colocalization and absent crop annotations. Image Quality Check uses full coverage unless Quick sample is selected. The decision uses the aggregate fraction per channel. The quality report includes the finite sample count and worst sampled frame.

Run analysis only supports compatible plot and script edits. Review the saved source run in the tooltip before starting.

## Batch processing in 0.1.46

Extra Measurements now indexes each candidate by its ROI bounds before applying the existing exact centroid or overlap rule. Assignment thresholds, tie-breaking, classifications and measurement names are unchanged.

With CI DL Segmentation 0.4.18, Inspect shows how much histogram measurement time overlapped the next image. The time bar counts shared intervals once. See segmentation-metrics.json for gross measurements, overlapSeconds and pipelinedFields. The workflow runner still processes a whole step before starting the next step.
