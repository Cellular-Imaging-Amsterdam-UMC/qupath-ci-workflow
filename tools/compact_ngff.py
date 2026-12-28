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
        if not np.array_equal(np.asarray(src[sel]),dst[sel],equal_nan=True):
            raise ValueError(f"Pixel mismatch at {start}")


def add_previews(target, datasets, dims, codec, nested, verify):
    """Extend a short HCS pyramid by 2x XY averaging, one bounded chunk at a time."""
    import dask.array as da
    while len(datasets)<4:
        last=child(target,datasets[-1]["path"])
        array=zarr.open_array(str(last),mode="r")
        if max(array.shape[-2:])<=256 or min(array.shape[-2:])<2:
            break
        spec=deepcopy(datasets[-1])
        prefix="s" if datasets[0]["path"].startswith("s") else ""
        spec["path"]=prefix+str(len(datasets))
        path=child(target,spec["path"])
        transforms=spec["coordinateTransformations"]
        scale=next(t["scale"] for t in transforms if t["type"]=="scale")
        offset=next((t["translation"] for t in transforms if t["type"]=="translation"),None)
        if offset is None:
            offset=[0.0]*len(dims)
            transforms.append({"type":"translation","translation":offset})
        for axis in (-2,-1):
            offset[axis]+=scale[axis]/2
            scale[axis]*=2
        data=da.from_zarr(array)
        padded=da.pad(data,[(0,0)]*(data.ndim-2)+[(0,n%2) for n in data.shape[-2:]],mode="edge")
        avg=da.coarsen(np.mean,padded,{data.ndim-1:2,data.ndim-2:2})
        if np.issubdtype(data.dtype,np.integer):
            avg=da.rint(avg)
        shape=chunks(avg.shape,dims,data.dtype.itemsize)
        output=zarr.create_array(str(path),shape=avg.shape,chunks=shape,dtype=data.dtype,
                zarr_format=2,compressors=codec,chunk_key_encoding={"name":"v2","separator":"/" if nested else "."},
                config={"write_empty_chunks":True})
        preview=avg.astype(data.dtype).rechunk(shape)
        da.store(preview,output,scheduler="synchronous")
        if verify:
            with dask.config.set(scheduler="synchronous"):
                verify_level(preview,output)
        if (last/'.zattrs').is_file(): shutil.copyfile(last/'.zattrs',path/'.zattrs')
        datasets.append(spec)


def write_levels(target, ms, datasets, codec, nested):
    """Keep the per-frame chunk policy independent of ngff-zarr's memory heuristic."""
    if all(img.data.chunksize == img.data.shape for img in ms.images):
        ng.to_ngff_zarr(target, ms, version="0.4", compressor=codec)
        return
    # In ngff-zarr 0.38, the large-array writer increases short axes (including
    # T) to the entire dimension, and changes edge chunks to exact divisors.
    # This can turn 10 x 41 x 512 x 512 into a single 410 MiB chunk. Retain the
    # NGFF reader's axes, metadata and arrays, but write these multi-chunk
    # levels directly through the public Zarr v2 and Dask streaming interfaces.
    import dask.array as da
    root = zarr.create_group(store=str(target), zarr_format=2)
    for img, dataset in zip(ms.images, datasets):
        child(target, dataset["path"])  # reject paths outside the new store
        data = img.data
        output = root.create_array(
            dataset["path"], shape=data.shape, dtype=data.dtype,
            chunks=data.chunksize, compressors=codec,
            chunk_key_encoding={"name": "v2", "separator": "/" if nested else "."},
            config={"write_empty_chunks": True},
        )
        output.attrs["_ARRAY_DIMENSIONS"] = list(img.dims)
        da.store(data, output, scheduler="synchronous")


def image(source, target, attrs, *, verify, nested, keep_levels, hcs):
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
    preview=hcs and 'image-label' not in attrs and not keep_levels
    if preview:
        keep=1
        while keep<min(4,len(datasets)) and max(ms.images[keep-1].data.shape[-2:])>256:
            keep+=1
    elif not keep_levels:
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
    # Keep the original per-level transforms and vendor metadata independently.
    codec=Blosc(cname="zstd" if hcs else "lz4",clevel=3,shuffle=Blosc.SHUFFLE)
    with dask.config.set(scheduler="synchronous"), zarr.config.set({'array.write_empty_chunks': True}):
        write_levels(target, ms, datasets[:keep], codec, nested)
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
    if preview:
        add_previews(target,layout[0]["datasets"],ms.images[0].dims,codec,nested,verify)
        dump(target/'.zattrs',attrs)
    return {Path(ds['path']).parts[0] for ds in datasets}


def group(source, target, options):
    if source.is_symlink(): raise ValueError("Symlinks not supported")
    attrs=load(source/'.zattrs') if (source/'.zattrs').is_file() else {}
    if 'plate' in attrs or 'well' in attrs:
        options=dict(options,hcs=True)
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


def convert(source, dest, *, verify=False, nested=False, keep_levels=False, omero=False, hcs=False):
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
            group(source,staged/'0',dict(verify=verify,nested=nested,keep_levels=keep_levels,hcs=hcs))
            dump(staged/'.zgroup',dict(zarr_format=2))
            dump(staged/'.zattrs',{'bioformats2raw.layout':3})
            folder=staged/'OME'
            folder.mkdir()
            shutil.copyfile(source/'OME/METADATA.ome.xml',folder/'METADATA.ome.xml')
            dump(folder/'.zgroup',dict(zarr_format=2))
            dump(folder/'.zattrs',{'series':['0']})
        else:
            group(source,staged,dict(verify=verify,nested=nested,keep_levels=keep_levels,hcs=hcs))
        staged.rename(dest)


def worker():
    # Java supplies only paths inside the new run. Java publishes the result
    # after this process has closed every source handle.
    for line in sys.stdin:
        try:
            src,dst,hcs=json.loads(line)
            source,dest=Path(src),Path(dst)
            with contextlib.redirect_stdout(sys.stderr):
                convert(source,dest,keep_levels=not hcs,hcs=hcs,verify=hcs)
            print("READY",flush=True)
        except Exception as error:
            print("ERROR "+str(error).replace("\n"," ").replace("\r"," "),flush=True)


if __name__=="__main__" and sys.argv[1:]==["--worker"]:
    worker()
elif __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source",type=Path)
    parser.add_argument("dest",type=Path)
    parser.add_argument("--hcs",action="store_true",help="Use plate defaults for an individual field")
    parser.add_argument("--verify",action="store_true")
    parser.add_argument("--nested",action="store_true",help="Keep slash-separated chunk paths")
    parser.add_argument("--keep-levels",action="store_true")
    parser.add_argument("--omero",action="store_true",help="Wrap one image in bioformats2raw layout 3 for rich OMERO import")
    args=vars(parser.parse_args())
    convert(**args)
