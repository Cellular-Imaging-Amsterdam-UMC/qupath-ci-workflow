from pathlib import Path
import numpy as np,tifffile,sys
rng=np.random.default_rng(42)
y,x=np.mgrid[:256,:320]
frames=[]
for t in range(60):
    plane=rng.normal(360,36,x.shape)
    for i in range(16):
        xx=42+76*(i%4)+19*np.sin(.136*t+i*3)
        yy=36+62*(i//4)+17*np.cos(.17*t+i)
        amp=1200+310*np.sin(.3*t+i)
        plane+=amp*np.exp(-((x-xx)**2+(y-yy)**2)/(2*(1.08+i*.018)**2))
    frames.append(plane.astype('uint16'))
tifffile.imwrite(Path(sys.argv[1])/'Moving spots.ome.tif',np.stack(frames),metadata={'axes':'TYX','TimeIncrement':5.0,'TimeIncrementUnit':'s','PhysicalSizeX':.13,'PhysicalSizeY':.13,'PhysicalSizeXUnit':'µm','PhysicalSizeYUnit':'µm'},photometric='minisblack')
