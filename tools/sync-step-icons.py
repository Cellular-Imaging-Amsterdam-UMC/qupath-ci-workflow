
"""Regenerate the menu PNGs from the artwork used by the workflow graph."""
import json
from pathlib import Path
from resvg_py import svg_to_bytes

workflow = Path(__file__).resolve().parents[1]
art = json.loads((workflow / "web/step-icons.json").read_text(encoding="utf-8"))
targets = {
    "analysis": ("cianalysis", "analysis"),
    "deconvolve": ("cideconvolve", "lens"),
    "denoise": ("cidenoise", "waves"),
    "dl-segmentation": ("cidl", "cells"),
    "pixel-classifier": ("cipixel", "pixels"),
    "object-classifier": ("ciobjects", "objects"),
    "spectral-unmixing": ("cispectralunmixing", "channels"),
    "tools": ("citools", "ruler"),
}
for repository, (package, icon) in targets.items():
    resource = workflow.parent / f"qupath-ci-{repository}" / f"src/main/resources/qupath/ext/{package}/workflow-step.png"
    resource.parent.mkdir(parents=True, exist_ok=True)
    resource.write_bytes(bytes(svg_to_bytes(svg_string=art[icon], width=72, height=72)))
