"""Local export and headless smoke test. Supply the QuPath app and CI JAR classpath."""
import json
import os
import subprocess
import sys
import tempfile
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile

import numpy as np
import zarr


def step(name, kind, **settings):
    return dict(id=name, kind=kind, x=10, y=10, settings=settings)


def link(source, target, port="IMAGES"):
    return dict(source=source, target=target, port=port)


def image(group):
    y, x = np.ogrid[:128, :144]
    dapi = sum(14000 * np.exp(-((x - cx) ** 2 + (y - cy) ** 2) / 40)
               for cx in (32, 99) for cy in (32, 92))
    data = np.stack([dapi, dapi / 2]).astype("<u2")[None, :, None]
    group.create_array("0", data=data, chunks=data.shape, compressor=None)
    axes = [dict(name="t", type="time", unit="second"), dict(name="c", type="channel")]
    axes += [dict(name=k, type="space", unit="micrometer") for k in "zyx"]
    transform = [dict(type="scale", scale=[1, 1, 1, .5, .5])]
    group.attrs["multiscales"] = [dict(version="0.4", axes=axes, name="Test",
                                      datasets=[dict(path="0", coordinateTransformations=transform)])]
    group.attrs["omero"] = dict(channels=[dict(label="DAPI", color="003CFF"),
                                          dict(label="FITC", color="00FF55")])


def invoke(name, *args, fail=False, **variables):
    env = dict(os.environ)
    for key in ("QUPATH_CI_ALLOW_SCRIPTS", "QUPATH_CI_ANIMATION", "QUPATH_CI_STATUS"):
        env.pop(key, None)
    env.update(QUPATH_CI_BILAYERS="1", **variables)
    result = subprocess.run(["java", "-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED",
                             "-cp", sys.argv[1], "qupath.ext.ciworkflow." + name, *args],
                            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180)
    assert (result.returncode != 0) == fail, result.stdout[-2500:]


def bundle(root, spec, *flags, fail=False):
    root.mkdir(exist_ok=True)
    workflow = root / "source.json"
    initial = json.dumps(spec).encode()
    workflow.write_bytes(initial)
    output = root / "test.ciworkflow.zip"
    invoke("WorkflowBundle", workflow, output, *flags, fail=fail)
    assert initial == workflow.read_bytes()
    if fail:
        assert not output.exists()
        return
    with ZipFile(output) as archive:
        manifest = json.loads(archive.read("manifest.json"))
        assert manifest["format"] == "qupath-ci-workflow" and manifest["version"] == 1
        assert {a["path"] for a in manifest["assets"]} == set(archive.namelist()) - {"manifest.json"}
        for asset in manifest["assets"]:
            content = archive.read(asset["path"])
            assert asset["size"] == len(content)
            assert asset["sha256"] == sha256(content).hexdigest()
        graph = archive.read("workflow.json")
        assert b"private" not in graph and b"projectImages" not in graph
        return manifest, json.loads(graph)


def run(root, plate):
    root.mkdir()
    source = root / "input.ome.zarr"
    store = zarr.open_group(str(source), mode="w-", zarr_format=2)
    if plate:
        store.attrs["plate"] = dict(version="0.4", name="Test", columns=[dict(name="1")],
                                    rows=[dict(name="A")], field_count=2,
                                    wells=[dict(path="A/1", rowIndex=0, columnIndex=0)])
        well = store.create_group("A/1")
        well.attrs["well"] = dict(version="0.4", images=[dict(path="0"), dict(path="1")])
        for i in ("0", "1"):
            image(well.create_group(i))
        first = step("source", "HCS_PLATE", platePath="/private/data.zarr", keepOutputInProject=True,
                     wells=dict(A01=dict(selected=True, content="E")))
    else:
        image(store)
        first = step("source", "INPUT", projectImages=[dict(id="33", name="private")])
    graph = dict(version=1, steps=[
        first, step("check", "IMAGE_CHECK", calibration=True, channels=["DAPI", "FITC"],
                    saturation=False, maxPercent=1, onFailure="STOP"),
        step("detect", "WATERSHED", detectionImage="DAPI", threshold=600, makeMeasurements=True),
        step("save", "EXPORT", images=True, detectionLabels=True, detectionMeasurements=True)],
        links=[link("source", "check"), link("check", "detect"), link("detect", "save", "OBJECTS")])
    manifest, recipe = bundle(root, graph)
    assert not manifest["scripts"] and manifest["input"] == ("plate" if plate else "images")
    inputs = []
    options = {}
    if plate:
        settings = recipe["steps"][0]["settings"]
        assert not settings["keepOutputInProject"] and "platePath" not in settings
        assert settings["wells"] == first["settings"]["wells"]
        settings["platePath"] = str(source)
        _, all_fields = bundle(root / "all", graph, "--all-wells")
        assert "wells" not in all_fields["steps"][0]["settings"]
        options["QUPATH_CI_ANIMATION"] = str(root / "replay.html")
    else:
        inputs.append(source)
    (root / "workflow.json").write_text(json.dumps(recipe))
    invoke("HeadlessWorkflow", root / "workflow.json", root / "project", *inputs,
           QUPATH_CI_STATUS=str(root / "status.json"), **options)
    status = json.loads((root / "status.json").read_bytes())
    assert status["state"] == "Finished"
    assert len(status["sources"]) == len(status["exports"]["save"]) == (2 if plate else 1)
    output = Path(status["output"])
    assert (output / "animation.zip").exists() == plate
    assert status["metrics"]["detect"]["objects"] == (8 if plate else 4)
    for item in (output / "save").glob("000*-*"):
        assert len((item / "detection-measurements.csv").read_bytes().splitlines()) == 5
        labels = item / "image.ome.zarr" / "labels" / "detections"
        assert zarr.open_group(str(labels), mode="r")["0"][:].max() == 4
    if plate:
        assert {r["field"] for r in status["exports"]["save"]} == {"A/1/0", "A/1/1"}
        html = (root / "replay.html").read_text(encoding="utf-8")
        replay, _ = json.JSONDecoder().raw_decode(html.split("const D=", 1)[1])
        assert len(replay["wellReplays"]) == 1 and replay["sources"] == 2


def restrictions(root):
    source = step("src", "INPUT")
    script = step("script", "ANALYSIS", python="/private/bin", scriptName="test.py",
                  password="private", script="print('ok')")
    send = step("send", "OMERO_RESULTS", token="private")
    graph = dict(version=1, steps=[source, script, send],
                 links=[link("src", "script"), link("script", "send", "RESULTS")])
    bundle(root / "remote", graph, fail=True)
    send["bypass"] = True
    manifest, recipe = bundle(root / "trusted", graph)
    assert manifest["scripts"] and len(recipe["steps"]) == 2
    recipe_path = root / "workflow.json"
    recipe_path.write_text(json.dumps(recipe))
    invoke("HeadlessWorkflow", recipe_path, root / "denied", fail=True, QUPATH_CI_STATUS=str(root / "deny.json"))
    assert not (root / "denied").exists()
    assert "QUPATH_CI_ALLOW_SCRIPTS" in json.loads((root / "deny.json").read_bytes())["message"]
    graph["steps"].append(step("plate", "HCS_PLATE"))
    bundle(root / "mixed", graph, fail=True)
    model = root / "asset" / "model"
    model.mkdir(parents=True)
    (model / "instanseg.pt").write_bytes(b"synthetic fixture")
    (model / "credentials.txt").write_bytes(b"private")
    seg = step("seg", "SEGMENTATION", model=str(model), engine="INSTANSEG", python="/private/bin")
    graph = dict(version=1, steps=[source, seg], links=[link("src", "seg")])
    manifest, recipe = bundle(root / "asset", graph)
    assert len(manifest["assets"]) == 2
    assert recipe["steps"][1]["settings"]["model"] == "assets/seg/model"
    assert manifest["assets"][1]["path"] == "assets/seg/model/instanseg.pt"


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="ci-bilayers-") as directory:
        folder = Path(directory)
        restrictions(folder)
        run(folder / "image", False)
        run(folder / "plate", True)
    print("BILAYERS_IMAGE_PLATE_HTML_AND_PORTABILITY_OK")
