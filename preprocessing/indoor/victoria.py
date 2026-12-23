"""UVic BLE spatial stress test. Monitored rectangles are policy zones, not surveyed classrooms."""

from collections import Counter
from zipfile import ZipFile

import numpy as np
from sklearn.neighbors import KNeighborsRegressor

from .gate import spatial

# Lower sections of the four published maps. No test RSSI or true position enters the estimator.
ZONES = {
    "EOW3rdFloorBLE": (-12, -6, 14, 7),
    "EOW4thFloorBLE": (-12, -6, 14, 7),
    "ECS1stFloorBLE": (-5, -8, 12, 3),
    "ECS5thFloorBLE": (-6, -14, 9, 8),
}


def blocks(archive, site, section):
    with archive.open(f"WiFi_BLE_RSSI_SQI/{site}/{section}_DATASET.csv") as stream:
        data = np.loadtxt(stream, delimiter=",")
    # Time resets between measurements. Keep constant-position trials for offline
    # evaluation, using truth only as a group key, never a feature.
    changes = (np.diff(data[:, 0]) < 0) | np.any(np.diff(data[:, 1:3], axis=0), axis=1)
    results = []
    for trial in np.split(data, np.flatnonzero(changes) + 1):
        valid = ((trial[:, 3:] < 0) & (trial[:, 3:] >= -127)).all(axis=1)
        t = trial[valid]
        if not len(t):
            continue
        station = t[0, 1:3]
        bins = np.floor(t[:, 0] / 2)
        for segment in np.split(t, np.flatnonzero(np.diff(bins)) + 1):
            if len(segment) >= 3:
                results.append([*station, *np.median(segment[:, 3:], axis=0)])
    arr = np.array(results)
    return arr[:, :2], arr[:, 2:], len(data)


def predict(xy, x, query):
    # Leave out entire reference locations to estimate the error of a new location.
    places, index = np.unique(xy, axis=0, return_inverse=True)
    index = index.ravel()
    fingerprints = np.stack(
        [np.median(x[index == i], axis=0) for i in range(len(places))]
    )
    errors = []
    for i in range(len(places)):
        train = np.arange(len(places)) != i
        knn = KNeighborsRegressor(n_neighbors=5, weights="distance")
        knn.fit(fingerprints[train], places[train])
        residuals = np.linalg.norm(knn.predict(x[index == i]) - places[i], axis=1)
        errors.extend(residuals.tolist())
    radius = np.quantile(errors, 0.95, method="higher")
    estimator = KNeighborsRegressor(n_neighbors=5, weights="distance").fit(
        fingerprints, places
    )
    return estimator.predict(query), float(radius)


def zone_truth(bounds, xy):
    left, bottom, right, top = bounds
    x, y = xy.T
    inside = (left < x) & (x < right) & (bottom < y) & (y < top)
    return np.where(inside, "ANOMALY", "NORMAL")


def victoria(root, out):
    results = {}
    with ZipFile(root / "router.zip") as z:
        for site, bounds in ZONES.items():
            xy, train, n_train = blocks(z, site, "TRAIN")
            target, query, n_test = blocks(z, site, "TEST")
            left, bottom, right, top = bounds
            x, y = target.T
            clear = (left != x) & (right != x) & (bottom != y) & (top != y)
            target, query = target[clear], query[clear]
            # Exclude exact coordinate reuse between published partitions from fitting.
            held = set(map(tuple, target))
            eligible = np.array([tuple(p) not in held for p in xy])
            estimates, radius = predict(xy[eligible], train[eligible], query)
            actions = np.array(
                [
                    spatial(bounds, float(x), float(y), radius * 2, radius * 2, 0)
                    for x, y in estimates
                ]
            )
            admitted = np.isin(actions, ("KEEP", "DROP_OUTSIDE"))
            target, query = target[admitted], query[admitted]
            estimates, actions = estimates[admitted], actions[admitted]
            truth = zone_truth(bounds, target)
            np.savez_compressed(
                out / f"uvic-{site}.npz",
                bounds=bounds,
                train_xy=xy[eligible],
                train_rssi=train[eligible],
                test_xy=target,
                test_rssi=query,
                estimate=estimates,
                radius=radius,
                action=actions,
                truth=truth,
            )
            results[site] = {
                "raw_rows": n_train + n_test,
                "train_blocks": int(eligible.sum()),
                "overlap_removed": int((~eligible).sum()),
                "test_blocks": len(target),
                "test_positions": len(set(map(tuple, target))),
                "excluded_blocks": int((~admitted).sum() + (~clear).sum()),
                "train_p95_m": round(radius, 3),
                "test_p95_m": round(
                    float(
                        np.quantile(np.linalg.norm(estimates - target, axis=1), 0.95)
                    ),
                    3,
                )
                if len(target)
                else None,
                "by_truth": {
                    str(k): dict(Counter(actions[truth == k].tolist()))
                    for k in np.unique(truth)
                },
            }
    return results
