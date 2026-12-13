"""Run with python tools/test_compact_ngff.py in the Standalone Python environment."""
from pathlib import Path
import tempfile
import unittest
import json

import numpy as np
import zarr

from compact_ngff import chunks, convert, load


def group(path, attrs):
    path.mkdir(parents=True,exist_ok=True)
    (path/'.zgroup').write_text('{"zarr_format":2}')
    (path/'.zattrs').write_text(json.dumps(attrs))


def image(path,labels=False):
    axes = [{"name":v,"type":"space" if v in "zyx" else "channel" if v=="c" else "time"} for v in "tczyx"]
    attrs={"multiscales":[dict(version="0.4",axes=axes,datasets=[])]}
    if labels:
        attrs["image-label"]={"source":{"image":"../../"},"version":"0.4"}
    for i in range(2):
        attrs["multiscales"][0]["datasets"].append(dict(path=str(i),coordinateTransformations=[dict(type="scale",scale=[7,1,1,2**i,2**i])]))
    group(path,attrs)
    for i in range(2):
        shape=(2,1 if labels else 2,2,64>>i,80>>i)
        a=zarr.create_array(str(path/str(i)),shape=shape,chunks=(1,1,1,32,32),dtype="<u4" if labels else ">u2",zarr_format=2)
        a[:]=np.arange(np.prod(shape)).reshape(shape)
    if not labels:
        (path/'OME').mkdir()
        (path/'OME/METADATA.ome.xml').write_bytes(b'<OME/>')
        group(path/'labels',{"labels":["cells"]})
        image(path/'labels/cells',True)


class CompactTest(unittest.TestCase):
    def test_limit(self):
        self.assertEqual(chunks((20,4,1,2008,2008),"tczyx",4),(1,4,1,2008,2008))
        for shape in ((2,4,31,2008,2008),(32,30,10,60000,100000)):
            self.assertLessEqual(np.prod(chunks(shape,"tczyx",4))*4,64*1024**2)

    def test_single_and_plate(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            src=root/"plate.ome.zarr"
            group(src,{"plate":{"version":"0.4","wells":[{"path":"A/1","rowIndex":0,"columnIndex":0}],
                                "rows":[{"name":"A"}],"columns":[{"name":"1"}]}})
            group(src/"A",{})
            group(src/"A/1",{"well":{"version":"0.4","images":[{"path":"0"}]}})
            image(src/"A/1/0")
            dest=root/"packed.ome.zarr"
            convert(src,dest,verify=True)
            out=dest/"A/1/0"
            self.assertEqual((out/'OME/METADATA.ome.xml').read_bytes(),b'<OME/>')
            self.assertEqual(load(dest/'.zattrs'),load(src/'.zattrs'))
            for sub in ('','labels/cells'):
                self.assertFalse((out/sub/'1').exists())
                array=load(out/sub/'0/.zarray')
                self.assertEqual(array['chunks'],[1,*array['shape'][1:]])
                self.assertEqual(array["dimension_separator"],".")
                self.assertTrue((out/sub/'0/1.0.0.0.0').exists())
            self.assertTrue((src/'A/1/0/1').exists())
            with self.assertRaises(ValueError):
                convert(src,dest)
            with self.assertRaises(ValueError):
                convert(src,src/'inside.ome.zarr')


if __name__=="__main__":
    unittest.main()
