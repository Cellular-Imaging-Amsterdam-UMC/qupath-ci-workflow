# Repository guidance

## Workflow project storage

Leave **Keep images in project** and **Keep fields in project** unchecked by default for all new workflow steps, including future image and plate steps. Apply this to the starter workflow, palette, MCP and generated workflows. Use `Workflow.Kind.offersRetention()` and `Workflow.Step.create` in the editor and write `settings.keepOutputInProject=false` in generated JSON. Preserve existing workflows and explicit user choices. Test both the initial checkbox state and save/reopen with the option enabled. Mixed plate and project sources require the user to enable field retention on all plates.

## Workflow step colors

Assign each new step a category in the exhaustive `Workflow.Kind.category()` switch. The graph and palette use that one category for both dark and light themes. Use `input` for image or plate sources, `prepare` for calibration, quality checks and pixel processing, `segment` for object creation, classification and filtering, `measure` for measurements, `script` for per-image scripts, `analysis` for analyses and reports, and `export` for saving or sending output. Preserve the data-type colors of ports and connections and the warning and error borders. Verify the step at full zoom and in overview mode.

Sort the two-column workflow palette by category from input through prepare, segment, measure, script and analysis to export. Start each category on a fresh row and keep related steps together in processing order within the category. New steps inherit their position from their category. Verify the order with optional extensions present and absent.

Use the extension logo at the upper left of each workflow settings window and in its title bar. Built-in steps use the CI Workflow logo. Check both the in-window heading and the stage icons when adding a dialog.

## CI catalog and documentation

When changing this extension, update its entry and the matching English GitHub Pages guide in the central [QuPath CI catalog](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-catalog) as part of the same change. Keep released versions, compatible QuPath versions, dependency and model instructions, menu labels, workflow ports, and training instructions accurate. Verify a published JAR before listing it in the catalog. For an unreleased change, update the matching guide when needed and advance the catalog entry as part of publishing the release.

Edit the catalog repository's source data and guide content, then run `python tools/build.py` and `python tools/build.py --check` there. Include the catalog and Pages update with the extension change and link the two changes when they are reviewed or published separately.
