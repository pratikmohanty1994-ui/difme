import unittest
from footprint import compare, payments, services


def pod(name, app, image, start, ready, owner="ReplicaSet"):
    return {"metadata": {"namespace": "core", "name": name, "labels": {"app": app}, "ownerReferences": [{"kind": owner}]},
            "spec": {"containers": [{"name": "c", "image": image}]},
            "status": {"conditions": [{"type": "Ready", "status": "True", "lastTransitionTime": ready}],
                       "containerStatuses": [{"name": "c", "state": {"running": {"startedAt": start}}}]}}


class Footprint(unittest.TestCase):
    def test_reads_our_services_only(self):
        o, t = "ghcr.io/pratikmohanty1994-ui/difme-a:0.1.0", "2026-12-24T10:00:"
        pods = {"items": [pod("a-1", "a", o, t + "00Z", t + "07Z"), pod("a-2", "a", o, t + "00Z", t + "04Z"),
                          pod("k-1", "k", "quay.io/k", t + "00Z", t + "09Z"), pod("j-1", "j", o, t + "00Z", t + "09Z", "Job")]}
        self.assertEqual(services(pods, "core a-1 10m 100Mi\ncore a-2 9m 1Gi\ncore k-1 1m 5Mi"), {"core/a": {"memoryMi": 1024, "startS": 7}})

    def test_reads_the_k6_summary(self):
        self.assertEqual(payments("http_req_duration..............: avg=9ms p(50)=8ms p(95)=20ms p(99)=31ms max=1s\n"
                                  "{ phase:steady }.............: avg=9ms p(50)=8ms p(95)=20ms p(99)=1.2s max=2s\n"
                                  "http_reqs......................: 3150   69.9/s\n{ status:202 }...............: 3000   66.6/s\n"), {"perSecond": 66.6, "p99Ms": 1200.0})

    def test_names_what_grew_against_the_same_point(self):
        now = {"base,core": {"a": {"memoryMi": 200, "startS": 5}, "b": {"memoryMi": 60, "startS": 40}, "payments": {"perSecond": 80, "p99Ms": 90}}}
        old = {"base,core": {"a": {"memoryMi": 100, "startS": 4}, "b": {"memoryMi": 50, "startS": 90}, "c": {"memoryMi": 1}, "payments": {"perSecond": 100, "p99Ms": 80}}}
        lines, look = compare(now, [{"base": {}}, old])
        self.assertEqual(look, ["worse  a: memory 100 → 200 Mi   (base,core)", "worse  payments: payments accepted per second 100 → 80 /s   (base,core)"])
        self.assertIn("better b: start-up 90 → 40 s   (base,core)", lines)
        self.assertIn("not there now: c", lines[-1])
        self.assertEqual(compare(now, []), (["base,core: nothing to compare with yet"], []))


if __name__ == "__main__":
    unittest.main()
