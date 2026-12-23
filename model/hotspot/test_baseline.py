import unittest
from datetime import UTC, datetime

from baseline import DATA, REFERENCE, WINDOW, alerts, evaluate


class AlertTest(unittest.TestCase):
    def replay(self, *tail, gap=False):
        start = datetime(2026, 1, 1, tzinfo=UTC)
        windows = [(start + i * WINDOW, {"known": -90}) for i in range(REFERENCE)]
        for i, levels in enumerate(tail):
            offset = REFERENCE + i + int(gap and i > 0)
            windows.append((start + offset * WINDOW, levels))
        return list(alerts(windows))

    def test_new_ap_at_exact_floor(self):
        levels = {"known": -20, "test": -75}
        self.assertEqual(self.replay(levels, levels, levels), [(19, "test")])

    def test_must_be_consecutive_on_same_ap(self):
        one = {"x": -50}
        self.assertEqual(self.replay(one, one, gap=True), [])
        self.assertEqual(self.replay(one, {}, one, {"x": -76}, one, {"y": -25}), [])

    def test_measured_v1(self):
        results = [evaluate(p) for p in DATA.glob("*.zip")]
        self.assertEqual(len(results), 7)
        inside = [r for r in results if r["location"] == "INSIDE"]
        self.assertEqual([r["target_delay_s"] for r in inside], [20] * 6)
        self.assertEqual(sum(r["candidate_aps"] for r in results), 8)
        self.assertEqual(sum(r["unknown_alerts"] for r in results), 1)
        self.assertEqual(sum(r["normal_alerts"] for r in results), 0)
        self.assertEqual(next(r for r in results if r["zone"] == "hall-01")["target_delay_s"], 20)
