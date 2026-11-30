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
                           "PhysicalSizeXUnit": "µm", "PhysicalSizeYUnit": "µm"})

tz = np.stack([np.stack([a, a // 2]), np.stack([a // 3, a // 4])])
tifffile.imwrite(Path(sys.argv[1]).with_name("calibration-tz.ome.tif"), tz, ome=True,
                 photometric="minisblack", metadata={"axes": "TZYX"})