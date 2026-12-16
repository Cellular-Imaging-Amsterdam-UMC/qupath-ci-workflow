
import json
import sys
from pathlib import Path

import numpy as np
import tifffile
import zarr

base, source = Path(sys.argv[1]), sys.argv[2]
if source == "--verify":
    runs = base / "new-project" / "ci-workflows" / "headless" / "runs"
    run = next(runs.iterdir())
    report = json.loads((run / "run-summary.json").read_text(encoding="utf-8"))
    assert report["state"] == "Finished", report
    folder = next((run / "export").glob("0001-*"))
    image = zarr.open_group(folder / "image.ome.zarr", mode="r")
    assert set(image["labels"].attrs["labels"]) == {"detections"}
    mask = image["labels"]["detections"]["0"][:]
    assert np.count_nonzero(mask) > 0
    assert (folder / "detection-measurements.csv").stat().st_size > 100
    assert (run / "save/results/analysis/text.txt").read_text(encoding="utf-8").strip() == "HEADLESS_ANALYSIS_OK"
    assert (run / "save/results/report.pdf").read_bytes()[:5] == b"%PDF-"
    print("HEADLESS_OME_ZARR_LABELS_CSV_AND_ANALYSIS_OK")
    sys.exit()

pixels = tifffile.imread(source).squeeze()
assert pixels.ndim == 2, pixels.shape
group = zarr.open_group(base / "input.ome.zarr", mode="w", zarr_format=2)
group.create_array("0", data=pixels, chunks=(128, 128), compressor=None)
group.attrs["multiscales"] = [{"name":"input","version":"0.4", "axes":[
    {"name":"y","type":"space","unit":"micrometer"}, {"name":"x","type":"space","unit":"micrometer"}],
    "datasets":[{"path":"0","coordinateTransformations":[{"type":"scale","scale":[0.45,0.45]}]}]}]

def step(name, kind, **settings):
    return {"id":name,"kind":kind,"x":20,"y":20,"settings":settings}
def link(source,target,port="IMAGES"):
    return {"source":source,"target":target,"port":port}
graph = {"version":1,"steps":[step("input","INPUT"),
    step("check","IMAGE_CHECK",calibration=True,channels=[],saturation=False,maxPercent=1,onFailure="STOP"),
    step("calibrate","CALIBRATION",x=0.5,y=0.5),
    step("denoise","DENOISE",format="OME_TIFF",maxZ=False,tileSize=128,overlap=32,channels=[],device="CPU",
         python="",model="NOISE2NOISE_FMD",strength=0,weights="",context=""),
    step("segment","SEGMENTATION",engine="CELLPOSE",python="",model="cyto3",device="cpu",
         channels={"primary":{"index":0,"name":"Channel 1"}},downsample=2,diameter=0,threshold=0,flowThreshold=0.4,minDistance=1,
         spotRadius=2,expansion=0,mean=0,gaussian=0,annotations=False,excludeBorder=False,measurements=True,
         replaceSpots=False,cells=False,pixelSize=0),
    step("analysis","ANALYSIS",annotations=False,detections=True,python="",script='print("HEADLESS_ANALYSIS_OK")'),
    step("save","SAVE_RESULTS",text=True,tables=False,plots=False,images=False,pdf=True,
         pdfText=True,pdfTables=False,pdfPlots=False,pdfImages=False),
    step("export","EXPORT",images=True,detectionLabels=True,detectionMeasurements=True)],
    "links":[link("input","check"),link("check","calibrate"),link("calibrate","denoise"),link("denoise","segment"),
             link("segment","analysis","MEASUREMENTS"),link("analysis","save","RESULTS"),link("segment","export","OBJECTS")]}
(base / "headless.json").write_text(json.dumps(graph), encoding="utf-8")
