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
    def test_pyramid(self):
        with tempfile.TemporaryDirectory() as tmp:
            src=Path(tmp)/"source"
            dst=Path(tmp)/"result"
            axes=[{"name":v,"type":"space"} for v in "yx"]
            group(src,{"multiscales":[dict(version="0.4",axes=axes,datasets=[
                dict(path="0",coordinateTransformations=[dict(type="scale",scale=[2,1])])])]})
            x=np.arange(1025*49,dtype=np.uint16).reshape(1025,49)
            a=zarr.create_array(str(src/"0"),shape=x.shape,chunks=(256,49),dtype=x.dtype,zarr_format=2)
            a[:]=x
            convert(src,dst,hcs=True,verify=True)
            levels=load(dst/".zattrs")["multiscales"][0]["datasets"]
            self.assertEqual(len(levels),4)
            for i,level in enumerate(levels):
                out=dst/level["path"]
                self.assertEqual(load(out/".zarray")["compressor"]["cname"],"zstd")
                np.testing.assert_array_equal(zarr.open_array(str(out),mode="r")[:],x)
                if i:
                    self.assertEqual(level["coordinateTransformations"][1]["translation"],[2**i-1,(2**i-1)/2])
                pad=np.pad(x,[(0,n%2) for n in x.shape],mode="edge")
                x=np.rint(pad.reshape(pad.shape[0]//2,2,-1,2).mean(axis=(1,3))).astype(x.dtype)

    def test_movie_keeps_frames_separate_under_memory_pressure(self):
        import ngff_zarr as ng
        from unittest.mock import patch
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)/"source.ome.zarr"
            shape = (10, 5, 17, 26)
            axes = [{"name":v,"type":"time" if v=="t" else "space"} for v in "tzyx"]
            attrs = {"multiscales":[dict(version="0.4", axes=axes, datasets=[
                dict(path="0",coordinateTransformations=[dict(type="scale", scale=[75,.75,.15,.15])])])],
                "ci_drift":{"table":"sample.csv"}}
            group(src, attrs)
            arr = zarr.create_array(str(src/"0"), shape=shape, chunks=(1,1,17,26), dtype=">f4", zarr_format=2)
            arr[:] = np.arange(np.prod(shape), dtype=np.float32).reshape(shape)
            for nested in (False, True):
                dst = Path(tmp)/f"packed-{nested}.ome.zarr"
                with patch.object(ng.config, "memory_target", 1024):
                    convert(src,dst,keep_levels=True,nested=nested,verify=True)
                self.assertEqual(load(dst/".zattrs"), attrs)
                meta=load(dst/"0/.zarray")
                self.assertEqual(meta["chunks"], [1,5,17,26])
                self.assertEqual(meta["dimension_separator"], "/" if nested else ".")
                self.assertEqual(len([p for p in (dst/"0").rglob("*") if p.is_file() and p.name[0].isdigit()]), 10)
                np.testing.assert_array_equal(zarr.open_array(str(dst/"0"), mode="r")[:], arr[:])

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
