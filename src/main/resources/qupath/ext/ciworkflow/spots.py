"""CI Workflow spot worker. Planes arrive as little-endian float32 from QuPath."""
import json
import sys
from pathlib import Path

import numpy as np

Y, X = np.mgrid[-5:6, -5:6]
CORE = X**2 + Y**2 <= 4
RING = (X**2 + Y**2 >= 10) & (X**2 + Y**2 <= 25)
CENTRE = np.maximum(abs(X), abs(Y)) <= 2
BORDER = np.maximum(abs(X), abs(Y)) == 3


def planes(cfg):
    h, w = cfg["height"], cfg["width"]
    for _ in range(cfg["count"]):
        yield np.frombuffer(sys.stdin.buffer.read(h * w * 4), "<f4").reshape(h, w)


def detect(image, cfg):
    import cv2
    dog = cv2.GaussianBlur(image, (7, 7), 1.) - cv2.GaussianBlur(image, (15, 15), 2.6)
    sigma = float(cv2.meanStdDev(dog)[1].item())
    kernel = np.ones((7, 7), np.uint8)
    y, x = np.nonzero((dog == cv2.dilate(dog, kernel)) & (dog > cfg["threshold"] * sigma))
    keep = (y >= 5) & (x >= 5) & (y < image.shape[0]-5) & (x < image.shape[1]-5)
    y, x = y[keep], x[keep]
    patches = image[y[:, None, None]+Y, x[:, None, None]+X]
    bg = patches[:, RING]
    level = bg.mean(axis=1)
    intensity = patches[:, CORE].mean(axis=1) - level
    noise = bg.std(axis=1, ddof=1)
    snr = intensity / np.maximum(noise, 1.)
    keep = ((snr >= cfg["snr"]) & (noise > 0) &
            (np.sum(patches[:, CORE] > level[:, None], axis=1) >= cfg["support"]))
    return np.column_stack((x[keep], y[keep], intensity[keep], snr[keep]))


def fit_width(patch, px):
    from scipy.optimize import least_squares

    def residual(v):
        b, a, x, y, sx, sy = v
        return (b+a*np.exp(-.5*(((X-x)/sx)**2+((Y-y)/sy)**2))-patch).ravel()

    result = least_squares(residual, [0, max(1., patch.max()), 0, 0, 1.1, 1.1],
                           bounds=([-np.inf, 0, -1.5, -1.5, .4, .4], [np.inf, np.inf, 1.5, 1.5, 3.8, 3.8]), max_nfev=60)
    if not result.success or result.x[4:].min() <= .401:
        return np.nan
    return 2.354820045 * px * np.mean(result.x[4:])


def match(active, spots, t, cfg):
    from scipy.optimize import linear_sum_assignment
    from scipy.spatial.distance import cdist
    matched = {}
    if active and len(spots):
        if len(active) * (len(spots)+len(active)) > 16000000:
            raise ValueError("Too many nearby candidates for assignment. Increase the detection threshold.")
        last = [v[-1] for v in active]
        dist = cdist(np.array([z[1:3] for z in last], float), spots)
        dt = t - np.array([v[0] for v in last])[:, None]
        radius = np.clip(3.9*np.sqrt([v[-1] for v in last]), cfg["minRadius"], cfg["maxRadius"])[:, None]
        cost = (dist**2/dt + 3.*(dt-1)) / radius**2
        cost[dist > cfg["maxRadius"]] = 1e6
        # Dummy columns allow unmatched tracks without using brightness.
        ri, ci = linear_sum_assignment(np.hstack([cost, np.ones((len(active), len(active)))]))
        for i, j in zip(ri, ci):
            if j < len(spots):
                var = .85*last[i][-1] + .15*dist[i, j]**2/(2*dt[i, 0])
                matched[j] = (i, var)
    return matched


def track(cfg, folder):
    points = np.fromfile(folder/'xy.bin', dtype='>i4').reshape(-1, 3)
    points = points[np.lexsort(points[:, ::-1].T)]  # t, y, x restores raster order
    if len(points) != len(np.unique(points, axis=0)):
        raise ValueError("Duplicate candidate positions")
    offsets = np.searchsorted(points[:, 0], np.arange(cfg["count"]+1))
    active, finished = [], []
    for t, image in enumerate(planes(cfg)):
        spots = points[offsets[t]:offsets[t+1], :0:-1]
        x, y = spots.T
        patches = image[y[:, None, None]+Y, x[:, None, None]+X]
        patches = patches - patches[:, RING].mean(axis=1)[:, None, None]
        matched = match(active, spots, t, cfg)
        bg = patches[:, BORDER]
        sig = patches[:, CENTRE].mean(axis=1, dtype=float) - bg.mean(axis=1, dtype=float)
        snr = sig / np.maximum(bg.std(axis=1, dtype=float), 1.)
        for j, (xx, yy) in enumerate(spots):
            if j in matched:
                idx, var = matched[j]
            else:
                idx, var = len(active), 3.7
                active.append([])
            active[idx].append((t, xx, yy, sig[j], snr[j], patches[j].copy(), var))
        finished.extend(tr for tr in active if t-tr[-1][0] > cfg["gap"] and len(tr) >= cfg["minLength"])
        active = [tr for tr in active if t-tr[-1][0] <= cfg["gap"]]
    finished.extend(tr for tr in active if len(tr) >= cfg["minLength"])
    frames = [[] for _ in range(cfg["count"])]
    for i, trajectory in enumerate(finished, 1):
        width = fit_width(np.mean([r[5] for r in trajectory], axis=0), cfg['pixelSize'])
        coverage = len(trajectory)/(trajectory[-1][0]-trajectory[0][0]+1)
        valid = bool(np.isfinite(width) and width < cfg["maxWidth"] and coverage >= cfg["coverage"])
        for t, x, y, sig, snr, _, _ in trajectory:
            frames[t].append([i, int(x), int(y), sig, snr, float(width) if np.isfinite(width) else None, valid])
    with (folder/'tracks.jsonl').open('w', encoding='utf8') as out:
        for row in frames:
            print(json.dumps(row, allow_nan=False, separators=(',', ':')), file=out)


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    cfg = json.loads((folder/'settings.json').read_bytes())
    if cfg["tracking"]:
        track(cfg, folder)
    else:
        import cv2
        cv2.setNumThreads(1)
        with (folder/'spots.bin').open('wb') as out:
            for t, image in enumerate(planes(cfg)):
                spots = detect(image, cfg)
                np.column_stack([np.full(len(spots), t), spots]).astype('>f4').tofile(out)
