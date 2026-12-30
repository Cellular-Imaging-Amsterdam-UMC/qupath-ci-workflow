param([string]$Standalone = 'T:\QuPath\QuPath7-StandAlone-Full', [string]$Lessons, [switch]$Installed)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $Standalone).Path
$checkout = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$tag = [guid]::NewGuid().ToString('N').Substring(0,8)
$test = (New-Item -ItemType Directory -Force "$checkout/build/smoke-$tag").FullName
$user = (New-Item -ItemType Directory -Force "$test/user/extensions").FullName
$parent = Split-Path $checkout
foreach ($folder in 'qupath-ci-workflow','qupath-ci-mcp-server','qupath-ci-analysis','qupath-ci-denoise','qupath-ci-drift-correction','qupath-ci-dl-segmentation',
                    'qupath-ci-deconvolve','qupath-ci-spectral-unmixing','qupath-ci-pixel-classifier','qupath-ci-tools',
                    'qupath-ci-object-classifier','qupath-ci-hcs-ome-zarr','qupath-ci-confluence','qupath-ci-omero','qupath-ci-trackastra') {
    $jar = Get-ChildItem -LiteralPath "$parent/$folder/build/libs" -Filter "$folder-*.jar" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($null -ne $jar) { Copy-Item -LiteralPath $jar.FullName -Destination $user }
}
if (!$Lessons) { $Lessons = Join-Path $parent 'qp-lessons' }
$env:CI_WORKFLOW_LESSONS = (Resolve-Path -LiteralPath $Lessons).Path
$env:CI_WORKFLOW_TEST = $test
$env:CI_WORKFLOW_USER_PATH = if ($Installed) { Join-Path $root 'QuPathExtensions' } else { Join-Path $test 'user' }
$env:QUPATH_BASE = $root
$p = "$root\PythonEnvs\qupathenv"
$env:QUPATH_FULL_PYTHON = "$p\python.exe"
$env:PATH = "$p;$p\Library\bin;$p\Scripts;$env:PATH"
$env:CELLPOSE3_LEGACY_LOCAL_MODELS_PATH = "$root\models\cellpose3"
$env:HF_HUB_OFFLINE = '1'
$env:TRANSFORMERS_OFFLINE = '1'
& $env:QUPATH_FULL_PYTHON (Join-Path $PSScriptRoot "fixture.py") "$test/two-channels.ome.tif"
if ($LASTEXITCODE -ne 0) { throw "Could not create the test fixture." }
$log = Join-Path $test 'Smoke.log'
Write-Host $log
$arguments = @('-q', "-Dqupath.prefs.name=io.github.qupath/ci-workflow-test-$tag", "-Dqupath.cimcp.directory=$test\mcp",
    'script', (Join-Path $PSScriptRoot 'smoke.groovy'))
$console = Join-Path $root 'QuPath-v0.7.1-Windows\QuPath-0.7.1 (console).exe'
if (!(Test-Path -LiteralPath $console)) { $console = Join-Path $root 'QuPath-v0.7.0-Windows\QuPath-0.7.0 (console).exe' }
& $console @arguments *> $log
$code = $LASTEXITCODE
Get-Content -LiteralPath $log -Tail 35
if ($code -ne 0) { exit $code }
foreach ($marker in 'WORKFLOW_TYPED_BYPASS_OK','WORKFLOW_CHECK_PANEL_OK','WORKFLOW_RETE_OK','WORKFLOW_BATCH_AND_MCP_OK','WORKFLOW_EXTRA_BLOCKS_OK','WORKFLOW_SHARED_MCP_OK','WORKFLOW_TYPED_PORTS_OK','WORKFLOW_DATA_PORTS_OK','WORKFLOW_DATA_TOOLTIP_OK','WORKFLOW_CANVAS_CONNECTIONS_OK','WORKFLOW_PIXEL_OBJECTS_OK','WORKFLOW_OBJECT_STEPS_OK','WORKFLOW_MULTIPLE_DISTANCES_OK','WORKFLOW_AUTO_ARRANGE_OK','WORKFLOW_ROUTE_AND_SNAP_OK','WORKFLOW_GROOVY_OK','WORKFLOW_SKILLS_OK','WORKFLOW_PICKER_AND_AI_HELP_OK','WORKFLOW_IMAGE_CLEANUP_OK','WORKFLOW_MCP_SINGLE_IMAGE_OK','WORKFLOW_NATIVE_SETTINGS_OK','WORKFLOW_CALIBRATION_OK','WORKFLOW_STOP_ON_ERROR_OK','WORKFLOW_RESULTS_AND_WINDOWS_OK','WORKFLOW_EMPTY_RESULTS_OK','WORKFLOW_MENU_ICONS_OK','WORKFLOW_CHECK_PREP_EXPORT_OK','WORKFLOW_OBJECT_CLASSIFIER_OK','WORKFLOW_SAVE_RESULTS_OK','WORKFLOW_OUTPUT_RETENTION_OK','WORKFLOW_RECENT_AND_CLOSE_SAVE_OK') {
    if (!(Select-String -LiteralPath $log -SimpleMatch $marker -Quiet)) { throw "Missing $marker in $log" }
}
