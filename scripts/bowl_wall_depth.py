"""Estimate bowl depth from reconstructed inner-wall points (no truth weight input).

Usage: python bowl_wall_depth.py <folder with input-<id>.json, points-<id>.json> <id> [<id> ...]
Replicates ArVessel paraboloid bottom: depth(rho) = D * (1 - rho^2) below the rim plane.
"""
import json
import math
import sys

import numpy as np

DENSITY_NUTS = 0.63


def inside(u, v, poly):
    hit = False
    for i in range(len(poly)):
        x1, y1 = poly[i]
        x2, y2 = poly[(i + 1) % len(poly)]
        if (y1 > v) != (y2 > v) and u < (x2 - x1) * (v - y1) / (y2 - y1) + x1:
            hit = not hit
    return hit


def area(poly):
    return abs(sum(poly[i][0] * poly[(i + 1) % len(poly)][1] - poly[(i + 1) % len(poly)][0] * poly[i][1]
                   for i in range(len(poly)))) / 2


class Bowl:
    def __init__(self, rim, w, h):
        self.p = [(x * w, y * h) for x, y in rim]
        self.w, self.h = w, h
        a = x = y = 0.0
        for i in range(len(self.p)):
            s, t = self.p[i], self.p[(i + 1) % len(self.p)]
            c = s[0] * t[1] - t[0] * s[1]
            a += c; x += (s[0] + t[0]) * c; y += (s[1] + t[1]) * c
        self.cx, self.cy = x / (3 * a), y / (3 * a)

    def rho(self, u, v):
        dx, dy = u * self.w - self.cx, v * self.h - self.cy
        if math.hypot(dx, dy) < 1e-9:
            return 0.0
        reach = math.inf
        for i in range(len(self.p)):
            a, b = self.p[i], self.p[(i + 1) % len(self.p)]
            ex, ey = b[0] - a[0], b[1] - a[1]
            den = dx * ey - dy * ex
            if abs(den) < 1e-12:
                continue
            s = ((a[0] - self.cx) * ey - (a[1] - self.cy) * ex) / den
            t = ((a[0] - self.cx) * dy - (a[1] - self.cy) * dx) / den
            if s > 0 and -1e-9 <= t <= 1 + 1e-9:
                reach = min(reach, s)
        return min(1.0, 1 / reach) if math.isfinite(reach) else 1.0

    def edge_px(self, u, v):
        best = math.inf
        px, py = u * self.w, v * self.h
        for i in range(len(self.p)):
            a, b = self.p[i], self.p[(i + 1) % len(self.p)]
            dx, dy = b[0] - a[0], b[1] - a[1]
            t = max(0, min(1, ((px - a[0]) * dx + (py - a[1]) * dy) / (dx * dx + dy * dy)))
            best = min(best, math.hypot(px - a[0] - t * dx, py - a[1] - t * dy))
        return best


def fit_plane(pts):
    c = pts.mean(0)
    n = np.linalg.svd(pts - c)[2][2]
    if n[2] > 0:
        n = -n
    return n, -n.dot(c)


def robust_plane(pts, iters=400, tol=5.0, seed=0):
    rng = np.random.default_rng(seed)
    best = None
    for _ in range(iters):
        n, off = fit_plane(pts[rng.choice(len(pts), 3, replace=False)])
        inl = np.abs(pts @ n + off) <= tol
        if best is None or inl.sum() > best.sum():
            best = inl
    return fit_plane(pts[best])


def analyse(folder, ident):
    cfg = json.load(open(f"{folder}/input-{ident}.json"))
    data = json.load(open(f"{folder}/points-{ident}.json"))
    cam = data["camera"]
    w, h, fx, fy, cx, cy = (cam[k] for k in ("width", "height", "fx", "fy", "cx", "cy"))
    rim = [tuple(p) for p in cfg["rimPoints"]]
    food = [[tuple(p) for p in poly] for poly in cfg["foodPolygons"]]
    bowl = Bowl(rim, w, h)
    pts = np.array(data["points"], float)
    uv = np.c_[(pts[:, 0] / pts[:, 2] * fx + cx) / w, (pts[:, 1] / pts[:, 2] * fy + cy) / h]
    is_food = np.array([any(inside(u, v, p) for p in food) for u, v in uv])
    in_rim = np.array([inside(u, v, rim) for u, v in uv])
    edge = np.array([bowl.edge_px(u, v) for u, v in uv])
    band = in_rim & ~is_food & (edge <= 0.016 * w)
    wall = in_rim & ~is_food & ~band
    n, off = robust_plane(pts[band])
    below = -(pts @ n + off)  # mm below rim plane (positive = deeper)
    rho = np.array([bowl.rho(u, v) for u, v in uv])

    # Least squares D for depth = D (1 - rho^2) on wall points.
    g = 1 - rho[wall] ** 2
    d_fit = float(g @ below[wall] / (g @ g)) if wall.sum() else float("nan")
    resid = below[wall] - d_fit * g
    rmse = float(np.sqrt(np.mean(resid ** 2))) if wall.sum() else float("nan")
    # Leave-one-out spread via bootstrap for stability.
    rng = np.random.default_rng(1)
    boots = []
    idx = np.flatnonzero(wall)
    for _ in range(500):
        s = rng.choice(idx, len(idx))
        gs = 1 - rho[s] ** 2
        boots.append(gs @ below[s] / (gs @ gs))

    ray = np.array([(np.mean([p[0] for poly in food for p in poly]) * w - cx) / fx,
                    (np.mean([p[1] for poly in food for p in poly]) * h - cy) / fy, 1.0])
    rim_dist = -off / n.dot(ray)
    food_px = sum(area(p) for p in food) * w * h

    def grams(depth_mm):
        edge_depth = np.mean([depth_mm * (1 - bowl.rho(u, v) ** 2) for poly in food for u, v in poly])
        dist = -(off + edge_depth) / n.dot(ray)
        area_cm2 = food_px * (dist / fx) * (dist / fy) / 100
        heights = depth_mm * (1 - rho[is_food] ** 2) - below[is_food]
        hcm = np.clip(heights, 0, 300).mean() / 10
        return area_cm2, hcm, area_cm2 * hcm * DENSITY_NUTS

    # Same fit excluding the near-horizontal flange (rho >= 0.8).
    steep = wall & (rho < 0.8)
    gs = 1 - rho[steep] ** 2
    d_steep = float(gs @ below[steep] / (gs @ gs)) if steep.sum() else float("nan")
    rmse_steep = float(np.sqrt(np.mean((below[steep] - d_steep * gs) ** 2))) if steep.sum() else float("nan")
    bins = []
    for lo in (0.5, 0.6, 0.7, 0.8, 0.9):
        m = wall & (rho >= lo) & (rho < lo + 0.1)
        if m.any():
            bins.append({"rho": f"{lo:.1f}-{lo + .1:.1f}", "n": int(m.sum()),
                         "medianBelowMm": round(float(np.median(below[m])), 1)})
    return {
        "id": ident, "points": len(pts), "food": int(is_food.sum()), "band": int(band.sum()),
        "wall": int(wall.sum()), "rimDistanceMm": round(float(rim_dist), 1),
        "wallRhoRange": [round(float(rho[wall].min()), 2), round(float(rho[wall].max()), 2)] if wall.any() else None,
        "wallBins": bins,
        "fittedDepthMm": round(d_fit, 1), "fitRmseMm": round(rmse, 2),
        "fittedDepthP5P95": [round(float(np.percentile(boots, 5)), 1), round(float(np.percentile(boots, 95)), 1)],
        "check64": [round(x, 2) for x in grams(64.0)],
        "fitted": [round(x, 2) for x in grams(d_fit)],
        "steepPoints": int(steep.sum()), "steepDepthMm": round(d_steep, 1), "steepRmseMm": round(rmse_steep, 2),
        "steepFitted": [round(x, 2) for x in grams(d_steep)],
    }


if __name__ == "__main__":
    folder = sys.argv[1]
    out = [analyse(folder, i) for i in sys.argv[2:]]
    json.dump(out, open(f"{folder}/wall-depth-summary.json", "w"), ensure_ascii=False, indent=1)
    for r in out:
        print(json.dumps(r, ensure_ascii=False))
