
param([string]$Standalone = 'T:\QuPath\QuPath7-StandAlone-Full')
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath $Standalone).Path
$checkout = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$parent = Split-Path $checkout
$run = (New-Item -ItemType Directory -Force "$checkout/build/headless-$([guid]::NewGuid().ToString('N').Substring(0,8))").FullName
$stage = (New-Item -ItemType Directory "$run/extensions").FullName
foreach ($repo in 'workflow','analysis','denoise','drift-correction','dl-segmentation','deconvolve','object-classifier','pixel-classifier','spectral-unmixing','tools','hcs-ome-zarr','confluence','trackastra') {
    $jar = Get-ChildItem -LiteralPath "$parent/qupath-ci-$repo/build/libs" -Filter "qupath-ci-$repo-*.jar" |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    Copy-Item -LiteralPath $jar.FullName -Destination $stage
}
$p = "$root\PythonEnvs\qupathenv"
$env:PATH = "$p;$p\Library\bin;$p\Scripts;$env:PATH"
$env:QUPATH_FULL_PYTHON = "$p\python.exe"
$env:QUPATH_BASE = $root
$env:CELLPOSE3_LEGACY_LOCAL_MODELS_PATH = "$root\models\cellpose3"
$env:HF_HUB_OFFLINE = '1'
$env:TRANSFORMERS_OFFLINE = '1'
$fixture = "$parent/qp-lessons/resources/QP-ML-Train-Nuclei-Example/R01.tif"
& $env:QUPATH_FULL_PYTHON "$PSScriptRoot/headless-fixture.py" $run $fixture
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$app = Join-Path $root 'QuPath-v0.7.1-Windows\app'
if (!(Test-Path -LiteralPath $app)) { $app = Join-Path $root 'QuPath-v0.7.0-Windows\app' }
$jvm = Join-Path $env:JAVA_HOME 'bin/java.exe'
$log = "$run/headless.log"
Write-Host $log
& $jvm '-Djava.awt.headless=true' '--enable-native-access=ALL-UNNAMED' -cp "$app\*;$stage\*" qupath.ext.ciworkflow.HeadlessWorkflow "$run/headless.json" "$run/new-project" "$run/input.ome.zarr" *> $log
$code = $LASTEXITCODE
Get-Content -LiteralPath $log -Tail 18
if ($code -ne 0) { exit $code }
& $env:QUPATH_FULL_PYTHON "$PSScriptRoot/headless-fixture.py" $run --verify
exit $LASTEXITCODE
