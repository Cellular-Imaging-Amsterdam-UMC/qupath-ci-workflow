"""Full-resolution, per-plane measurements for QuPath ROIs."""
from collections import defaultdict
from itertools import combinations
import json
import math
from pathlib import Path

import numpy as np
from scipy.spatial import cKDTree
from skimage.filters import threshold_otsu
from skimage.measure import regionprops


def otsu(channel):
    sample = channel[np.isfinite(channel)]
    if not sample.size:
        return np.nan
    return threshold_otsu(sample, nbins=4096) if sample.min() != sample.max() else sample[0]


def intensity(values, prefix, channel):
    finite = channel[np.isfinite(channel)]
    for name in ("Sum", "MAD", "P10", "P25", "P75", "P90", "CV"):
        values[prefix + name] = None
    values[prefix + "Samples"] = finite.size
    if finite.size:
        values[prefix + "Sum"] = finite.sum()
        values[prefix + "MAD"] = np.median(np.abs(finite - np.median(finite)))
        for percentile, value in zip((10, 25, 75, 90), np.percentile(finite, [10, 25, 75, 90])):
            values[prefix + f"P{percentile}"] = value
        mean = finite.mean()
        if mean != 0:
            values[prefix + "CV"] = finite.std() / mean


def colocalize(values, prefix, samples, channels, limits):
    for i, j in combinations(range(len(channels)), 2):
        a, b = samples[:, i], samples[:, j]
        finite = np.isfinite(a) & np.isfinite(b)
        a, b = a[finite], b[finite]
        pair = prefix + channels[i] + " × " + channels[j] + ": "
        values[pair + "Paired samples"] = a.size
        correlation = None
        if a.size >= 2 and a.var() * a.size > max(1, a @ a) * 1e-14 and b.var() * b.size > max(1, b @ b) * 1e-14:
            correlation = np.corrcoef(a, b)[0, 1]
        values[pair + "Pearson r"] = correlation
        positive = not (np.any(a < 0) or np.any(b < 0))
        for source, target, first, second in ((a, b, i, j), (b, a, j, i)):
            key = prefix + f"Manders {channels[first]} in {channels[second]}"
            threshold = limits[second]
            total = source.sum()
            values[key] = (source[target > threshold].sum() / total
                           if positive and total > 0 and np.isfinite(threshold) else None)


def geometry(values, prefix, mask, item, scale):
    def put(label, value):
        values[prefix + label] = value

    y, x = np.nonzero(mask)
    put("Pixel count", x.size)
    if not x.size:
        return
    sx, sy, sz = scale
    for axis, coords, origin, factor in (("X", x, item["x"], sx), ("Y", y, item["y"], sy),
                                          ("Z", np.array([0]), item["z"], sz)):
        for name, pos in (("Centroid", coords.mean()), ("Min", coords.min()), ("Max (exclusive)", coords.max() + 1)):
            if item["points"] and name != "Centroid":
                continue
            coordinate = item.get("point" + axis, pos + origin) if item["points"] else pos + origin
            put(f"{name} {axis} (px)", coordinate)
            put(f"{name} {axis} (µm)", coordinate * factor if factor else None)
    if item["points"]:
        return
    region = regionprops(mask.view(np.uint8))[0]
    for name, area in (("Convex area", region.area_convex), ("Filled area", region.area_filled)):
        put(name + " (px²)", area)
        put(name + " (µm²)", area * sx * sy if sx and sy else None)
    major, minor = region.axis_major_length, region.axis_minor_length
    for name, length in (("Equivalent diameter", region.equivalent_diameter_area),
                         ("Major axis", major), ("Minor axis", minor),
                         ("Crofton perimeter", region.perimeter_crofton)):
        put(name + " (px)", length)
        put(name + " (µm)", length * (sx + sy) / 2 if sx and sy else None)
    put("Aspect ratio", major / minor if minor else None)
    put("Eccentricity", region.eccentricity)
    put("Extent", region.extent)
    put("Orientation (°)", math.degrees(region.orientation))
    put("Euler number", region.euler_number)


def intersection(a, b, dx=0, dy=0):
    """Count common mask pixels after translating the second mask."""
    bx, by = b["x"] + dx, b["y"] + dy
    x, y = max(a["x"], bx), max(a["y"], by)
    w = min(a["x"] + a["width"], bx + b["width"]) - x
    h = min(a["y"] + a["height"], by + b["height"]) - y
    if w <= 0 or h <= 0:
        return 0
    ax, ay = x - a["x"], y - a["y"]
    bx, by = x - bx, y - by
    return np.count_nonzero(a["mask"][ay:ay+h, ax:ax+w] & b["mask"][by:by+h, bx:bx+w])


def neighbors(group, radius, sx, sy):
    points = np.array([obj["center"] for obj in group]) * (sx, sy)
    tree = cKDTree(points)
    counts = tree.query_ball_point(points, radius, return_length=True) - 1
    distances, indices = tree.query(points, k=2)
    for index, (obj, distance, count) in enumerate(zip(group, distances[:, 1], counts)):
        values = obj["values"]
        other = indices[index, 1] if indices[index, 0] == index else indices[index, 0]
        values["Nearest neighbor index"] = group[other]["index"] + 1 if other < len(group) else None
        values["Nearest neighbor (µm)"] = distance if np.isfinite(distance) else None
        values["Neighbor radius (µm)"] = radius
        values["Neighbor count"] = count
        values["Touching neighbors"] = 0
        values["Shared boundary (µm)"] = 0


def record_overlap(source, target, count, sx, sy):
    values = source["values"]
    values["Overlapping objects"] += 1
    if count <= (values["Largest overlap (px²)"] or 0):
        return
    values["Overlap target index"] = target["index"] + 1
    values["Largest overlap (px²)"] = count
    values["Largest overlap (µm²)"] = count * sx * sy if sx and sy else None
    values["Overlap fraction of source"] = count / source["count"]
    values["Overlap fraction of target"] = count / target["count"]
    x, y = (math.floor(v) if source["points"] else round(v) for v in source["center"])
    x, y = x - target["x"], y - target["y"]
    inside = 0 <= x < target["width"] and 0 <= y < target["height"] and target["mask"][y, x]
    values["Centroid in target"] = int(inside)
    diff = np.subtract(source["center"], target["center"])
    values["Overlap centroid distance (µm)"] = np.linalg.norm(diff * (sx, sy)) if sx and sy else None


def relationships(plane, options, sx, sy):
    groups = defaultdict(list)
    for obj in plane:
        groups[obj["type"]].append(obj)
        if options["relationships"]:
            values = obj["values"]
            values.update({"Overlapping objects": 0, "Spot count": 0, "Overlap target index": None,
                           "Largest overlap (px²)": None,
                           "Largest overlap (µm²)": None, "Overlap fraction of source": None,
                           "Overlap fraction of target": None, "Centroid in target": None,
                           "Overlap centroid distance (µm)": None})
    if options["spatial"]:
        for group in groups.values():
            neighbors(group, options["radius"], sx, sy)
    # Sweep bounding boxes across each plane. Test masks only for local candidates.
    active = []
    best_spot = {}
    for a in sorted(plane, key=lambda obj: obj["x"]):
        active = [b for b in active if b["x"] + b["width"] >= a["x"]]
        for b in active:
            if b["y"] + b["height"] < a["y"] or a["y"] + a["height"] < b["y"]:
                continue
            if a["type"] == b["type"]:
                if not options["spatial"] or a["points"] or b["points"] or intersection(a, b):
                    continue
                length = (intersection(a, b, 1, 0) + intersection(a, b, -1, 0)) * sy
                length += (intersection(a, b, 0, 1) + intersection(a, b, 0, -1)) * sx
                if length:
                    for obj in (a, b):
                        obj["values"]["Touching neighbors"] += 1
                        obj["values"]["Shared boundary (µm)"] += length
            elif options["relationships"]:
                count = intersection(a, b)
                if count:
                    for source, target in ((a, b), (b, a)):
                        record_overlap(source, target, count, sx, sy)
                        if source["type"] == "Spot":
                            key = (source["index"], target["type"])
                            if key not in best_spot or count > best_spot[key][0]:
                                best_spot[key] = (count, target)
        active.append(a)
    for _, target in best_spot.values():
        target["values"]["Spot count"] += 1


def main():
    request = json.loads(Path("request.json").read_text(encoding="utf-8"))
    options, channels = request["options"], request["channels"]
    scale = request.get("sx"), request.get("sy"), request.get("sz")
    limits = {}
    for t, path in request.get("samples", {}).items():
        sample = np.fromfile(path, dtype=">f8").reshape(-1, len(channels))
        limits[int(t)] = [otsu(c) for c in sample.T]
    raw = np.memmap("pixels.bin", mode="r", dtype=np.uint8)
    planes = defaultdict(list)
    for item in request["masks"]:
        values = item["values"] = {}
        h, w, offset = item["height"], item["width"], item["offset"]
        size = h * w
        mask = raw[offset:offset+size].reshape(h, w).view(bool)
        offset += size
        item["mask"] = mask
        item["count"] = np.count_nonzero(mask)
        if not item["count"]:
            continue
        if options["relationships"] or options["spatial"]:
            values["Object index"] = item["index"] + 1
            ys, xs = np.nonzero(mask)
            item["center"] = (item.get("pointX", xs.mean() + item["x"]),
                              item.get("pointY", ys.mean() + item["y"]))
            planes[item["z"], item["t"]].append(item)
        regions = [("", mask)]
        if item["nucleus"]:
            nucleus = raw[offset:offset+size].reshape(h, w).view(bool) & mask
            offset += size
            regions.extend([("Nucleus: ", nucleus), ("Cytoplasm: ", mask & ~nucleus)])
        if options["intensity"] or options["colocalization"]:
            data = np.ndarray((h, w, len(channels)), dtype=">f8", buffer=raw, offset=offset)
        for prefix, region in regions:
            if options["shape"]:
                geometry(values, prefix, region, item, scale)
            if options["intensity"] or options["colocalization"]:
                samples = data[region].astype(np.float64)
                if options["intensity"]:
                    for name, channel in zip(channels, samples.T):
                        intensity(values, prefix + name + ": ", channel)
                if options["colocalization"]:
                    colocalize(values, prefix, samples, channels, limits[item["t"]])
    for plane in planes.values():
        relationships(plane, options, *scale[:2])
    with open("measurements.jsonl", "w", encoding="utf-8") as output:
        for item in request["masks"]:
            values = {key: float(v) if v is not None and np.isfinite(v) else None
                      for key, v in item["values"].items()}
            print(json.dumps({"index": item["index"], "values": values}, allow_nan=False), file=output)


if __name__ == "__main__":
    main()
