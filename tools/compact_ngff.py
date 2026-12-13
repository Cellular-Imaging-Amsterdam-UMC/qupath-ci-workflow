"""Compact OME-Zarr v0.4 layout for QuPath and BIOMERO.

Use a new destination. A source may be an image, label group or HCS plate.
"""
import argparse
from copy import deepcopy
import itertools
import json
import math
from pathlib import Path
import shutil
import sys
import contextlib
import tempfile

import dask
import ngff_zarr as ng
import numpy as np
from numcodecs import Blosc
import zarr

LIMIT = 64 * 1024**2
FIELD = 2048


def chunks(shape, dims, itemsize):
    """Keep T separate. Prefer an entire small field, then split Z, C and XY."""
    size = dict(zip(dims, shape))
    side = FIELD if max(size['y'], size['x']) <= FIELD else 1024
    result = {k: min(v, side) if k in ('x', 'y') else 1 if k == 't' else v for k,v in size.items()}
    for axis in ('z', 'c'):
        if axis in result:
            other = math.prod(result.values()) // result[axis]
            result[axis] = max(1, min(result[axis], LIMIT // (itemsize * other)))
    while math.prod(result.values()) * itemsize > LIMIT:
        k = max(('y','x'), key=result.get)
        result[k] = (result[k]+1)//2
    return tuple(result[d] for d in dims)


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def dump(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def child(path, key):
    result = (path / key).resolve()
    if not result.is_relative_to(path.resolve()) or result == path.resolve():
        raise ValueError(f"Invalid NGFF path {key}")
    return result


def flat_keys(array):
    """Use Zarr v2 dot keys understood by both Java readers. No payload recoding."""
    meta = load(array/'.zarray')
    if meta.get('dimension_separator','.') != '/':
        return
    rank = len(meta['shape'])
    for p in array.glob('/'.join(['[0-9]*']*rank)):
        parts = p.relative_to(array).parts
        if p.is_file() and all(v.isdigit() for v in parts):
            p.rename(array/'.'.join(parts))
    for directory in sorted((p for p in array.rglob('*') if p.is_dir()),reverse=True):
        directory.rmdir()
    meta['dimension_separator']='.'
    dump(array/'.zarray', meta)


def verify_level(src, dst):
    """Read both arrays in bounded chunks. No whole-plate or whole-slide materialization."""
    if src.shape != dst.shape or src.dtype.newbyteorder('=') != dst.dtype.newbyteorder('='):
        raise ValueError("Shape or dtype changed")
    for start in itertools.product(*(range(0,n,k) for n,k in zip(dst.shape,dst.chunks))):
        sel = tuple(slice(i,min(i+k,n)) for i,k,n in zip(start,dst.chunks,dst.shape))
        if not np.array_equal(src[sel],dst[sel],equal_nan=True):
            raise ValueError(f"Pixel mismatch at {start}")


def image(source, target, attrs, *, verify, nested, keep_levels):
    layout = attrs["multiscales"]
    if len(layout)!=1 or layout[0].get('version','0.4')!='0.4':
        raise ValueError(f"Expected one NGFF 0.4 multiscale image in {source}")
    datasets = layout[0]['datasets']
    if not datasets:
        raise ValueError("No intensity levels in the image")
    for spec in datasets:
        path=child(source,spec["path"])
        if not (path/'.zarray').is_file():
            raise ValueError(f"Missing level {path}")
    ms = ng.from_ngff_zarr(source)
    if len(ms.images)!=len(datasets):
        raise ValueError("Unexpected level count")
    keep=len(datasets)
    if not keep_levels:
        keep=1
        if 'image-label' not in attrs and max(ms.images[0].data.shape[-2:])>FIELD:
            while keep<len(datasets) and max(ms.images[keep-1].data.shape[-2:])>1024:
                keep+=1
    ms.images=ms.images[:keep]
    ms.metadata.datasets=ms.metadata.datasets[:keep]
    ms.scale_factors=[]
    for arr in ms.images:
        if tuple(arr.dims[-2:])!=('y','x'):
            raise ValueError("Expected Y and X as the last axes")
        arr.data=arr.data.rechunk(chunks(arr.data.shape,arr.dims,arr.data.dtype.itemsize))
    # Write through the public NGFF library and retain vendor metadata independently.
    with dask.config.set(scheduler="synchronous"), zarr.config.set({'array.write_empty_chunks': True}):
        ng.to_ngff_zarr(target,ms,version='0.4',compressor=Blosc(cname="lz4",clevel=3,shuffle=Blosc.SHUFFLE))
    (target/'.zmetadata').unlink(missing_ok=True)
    layout[0]["datasets"]=datasets[:keep]
    dump(target/'.zattrs',attrs)
    for i,ds in enumerate(datasets[:keep]):
        a,b=child(source,ds['path']),child(target,ds['path'])
        if (a/'.zattrs').is_file(): shutil.copyfile(a/'.zattrs',b/'.zattrs')
        if not nested: flat_keys(b)
        meta=load(b/'.zarray')
        if tuple(meta["chunks"])!=ms.images[i].data.chunksize:
            raise ValueError(f"Unexpected output chunks {meta['chunks']}")
        if tuple(meta["shape"])!=ms.images[i].data.shape:
            raise ValueError("NGFF output changed dimensions")
        if verify: verify_level(zarr.open_array(str(a),mode='r'),zarr.open_array(str(b),mode='r'))
    return {Path(ds['path']).parts[0] for ds in datasets}


def group(source, target, options):
    if source.is_symlink(): raise ValueError("Symlinks not supported")
    attrs=load(source/'.zattrs') if (source/'.zattrs').is_file() else {}
    skip=set()
    if 'multiscales' in attrs:
        skip=image(source,target,deepcopy(attrs),**options)
    else:
        target.mkdir(parents=True)
        for key in ('.zgroup','.zattrs'):
            if (source/key).exists(): shutil.copyfile(source/key,target/key)
    for path in source.iterdir():
        if path.name in skip or path.name in ('.zattrs','.zgroup','.zmetadata'): continue
        if path.is_symlink(): raise ValueError("Symlinks not supported")
        out=target/path.name
        if path.is_file(): shutil.copy2(path,out)
        elif (path/'.zgroup').is_file(): group(path,out,options)
        else: shutil.copytree(path,out)


def convert(source, dest, *, verify=False, nested=False, keep_levels=False, omero=False):
    source, dest = source.resolve(), dest.resolve()
    if dest.exists() or dest.is_relative_to(source) or not (source/'.zgroup').is_file():
        raise ValueError("Use an existing v2 store and a new destination outside it")
    dest.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.ci-ngff-',dir=dest.parent) as tmp:
        staged=Path(tmp)/'image.ome.zarr'
        if omero:
            if not (source/'OME/METADATA.ome.xml').is_file() or 'multiscales' not in load(source/'.zattrs'):
                raise ValueError("--omero requires a single image with OME/METADATA.ome.xml")
            staged.mkdir()
            group(source,staged/'0',dict(verify=verify,nested=nested,keep_levels=keep_levels))
            dump(staged/'.zgroup',dict(zarr_format=2))
            dump(staged/'.zattrs',{'bioformats2raw.layout':3})
            folder=staged/'OME'
            folder.mkdir()
            shutil.copyfile(source/'OME/METADATA.ome.xml',folder/'METADATA.ome.xml')
            dump(folder/'.zgroup',dict(zarr_format=2))
            dump(folder/'.zattrs',{'series':['0']})
        else:
            group(source,staged,dict(verify=verify,nested=nested,keep_levels=keep_levels))
        staged.rename(dest)


def worker():
    # Java supplies only paths inside the new run. Java publishes the result
    # after this process has closed every source handle.
    for line in sys.stdin:
        try:
            source, dest = map(Path,json.loads(line))
            with contextlib.redirect_stdout(sys.stderr):
                convert(source,dest,keep_levels=True)
            print("READY",flush=True)
        except Exception as error:
            print("ERROR "+str(error).replace("\n"," ").replace("\r"," "),flush=True)


if __name__=="__main__" and sys.argv[1:]==["--worker"]:
    worker()
elif __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source",type=Path)
    parser.add_argument("dest",type=Path)
    parser.add_argument("--verify",action="store_true")
    parser.add_argument("--nested",action="store_true",help="Keep slash-separated chunk paths")
    parser.add_argument("--keep-levels",action="store_true")
    parser.add_argument("--omero",action="store_true",help="Wrap one image in bioformats2raw layout 3 for rich OMERO import")
    args=vars(parser.parse_args())
    convert(**args)
