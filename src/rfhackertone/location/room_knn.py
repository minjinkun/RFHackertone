"""Frozen 3-NN exemplars from the four 2026-12-24 KST boundary recordings.

Only two relative spectrum features per active alert are retained. Verify the
rounded vectors from the original ZIP with sh location/room_test.sh --benchmark.
"""

from functools import cache

from sklearn.neighbors import KNeighborsClassifier
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler

INSIDE = (
    (-1.547845, 0.042167),
    (-1.319214, 0.092929),
    (-1.057786, 0.317548),
    (-1.845774, 0.160500),
    (-1.403500, 0.287024),
    (-1.072881, 0.346976),
    (2.848500, 0.509714),
    (1.637774, 0.676143),
    (-3.822536, 1.029095),
    (2.491321, 0.664762),
    (2.844060, 0.614429),
    (2.038357, 0.677286),
)
OUTSIDE = (
    (9.044369, 1.304571),
    (8.930643, 1.393238),
    (8.997810, 1.127524),
    (8.852762, 1.464619),
    (10.598738, 1.589476),
    (4.247048, 1.648238),
    (4.691714, 1.570429),
    (6.815417, 1.972190),
    (4.724917, 1.879286),
    (5.142786, 2.032238),
)


def knn(k=3):
    return make_pipeline(StandardScaler(), KNeighborsClassifier(n_neighbors=k, algorithm="kd_tree"))


@cache
def fitted_knn():
    return knn().fit(INSIDE + OUTSIDE, [True] * len(INSIDE) + [False] * len(OUTSIDE))
