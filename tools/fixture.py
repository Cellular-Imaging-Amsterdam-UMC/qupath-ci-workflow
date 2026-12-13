"""A synthetic two-channel image with bleed-through and physical calibration."""
import sys
from pathlib import Path
import numpy as np
import tifffile

y, x = np.mgrid[0:128, 0:128]
a = (200 + 15000 * np.exp(-((x - 60)**2 + (y - 60)**2) / 120)).astype(np.uint16)
b = np.uint16(a * .12 + 2000 * np.exp(-((x - 27)**2 + (y - 85)**2) / 70))
tifffile.imwrite(sys.argv[1], np.stack([a, b]), ome=True, photometric="minisblack",
                 metadata={"axes": "CYX", "PhysicalSizeX": .2, "PhysicalSizeY": .2,
                           "Channel": {"EmissionWavelength": [461, 509], "ExcitationWavelength": [405, 488]},
                           "MapAnnotation": {"SampleRefractiveIndex": "1.38", "PinholeAiryUnits": "1.2,0.9"},
                           "PhysicalSizeXUnit": "µm", "PhysicalSizeYUnit": "µm"})

tz = np.stack([np.stack([a, a // 2]), np.stack([a // 3, a // 4])])
tifffile.imwrite(Path(sys.argv[1]).with_name("calibration-tz.ome.tif"), tz, ome=True,
                 photometric="minisblack", metadata={"axes": "TZYX"})

stack = np.zeros((2, 2, 2, 64, 64), dtype=np.uint16)
stack[:, :, 0] = 90
stack[0, :, 1] = np.array([120, 240])[:, None, None]
stack[1, :, 1] = np.array([360, 480])[:, None, None]
metadata = {"axes": "TZCYX", "Channel": {"Name": ["Nuclei", "Signal"], "EmissionWavelength": [461, 509],
            "ExcitationWavelength": [405, 488], "AcquisitionMode": ["LaserScanningConfocalMicroscopy"] * 2},
            "MapAnnotation": {"SampleRefractiveIndex": "1.38", "PinholeAiryUnits": "1.2,0.9"},
            "PhysicalSizeX": .45, "PhysicalSizeY": .52, "PhysicalSizeXUnit": "µm", "PhysicalSizeYUnit": "µm"}
tifffile.imwrite(Path(sys.argv[1]).with_name("prep-source.ome.tif"), stack, ome=True,
                 photometric="minisblack", metadata=metadata)
stack[:, :, 1] = 65535
tifffile.imwrite(Path(sys.argv[1]).with_name("saturated.ome.tif"), stack, ome=True,
                 photometric="minisblack", metadata=metadata)
