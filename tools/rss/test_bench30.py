import json
import socket
import struct
from unittest.mock import patch

import traffic
import tempfile
import unittest
from pathlib import Path

import bench30 as bench


def manifest():
    pair = {role: dict(path="tool", sha256="a"*64) for role in ("client", "server")}
    return dict(runId="test-one", budget=600, isolated=True, reserved=[9900],
                ports=dict(client=[18090], server=[19090]),
                artifacts={v: pair for v in ("OLD", "BASE", "FIX", "H")},
                upstreams={k: ["one"] for k in ("direct", "mixed", "udp2raw")})


class Driver:
    now = 100
    closed = False
    error = None

    def preflight(self, m):
        self.deadlines = []

    def slot(self, i, version, link, deadline, sample):
        self.deadlines.append(deadline)
        if self.error:
            raise self.error
        self.now = deadline + (100 if not i else 0)

    def cleanup(self):
        self.closed = True
        return {"closed": True}


class BenchTest(unittest.TestCase):
    def test_invalid(self):
        for limit in (0, 601, 1799, 1800, 1801, True):
            with self.assertRaises(ValueError):
                bench.validate(manifest(), limit)
        for change in (lambda m: m["ports"]["server"].append(9900),
                       lambda m: m["ports"]["client"].append(65536),
                       lambda m: m["upstreams"]["mixed"].append("two"),
                       lambda m: m["artifacts"]["FIX"]["client"].update(sha256=""),
                       lambda m: m["artifacts"]["BASE"]["server"].update(sha256="b"*64)):
            m = manifest()
            change(m)
            with self.assertRaises(ValueError):
                bench.validate(m, 600)

    def test_deadlines(self):
        for seconds in (1, 599, 600):
            with tempfile.TemporaryDirectory() as d:
                driver = Driver()
                args = (manifest(), seconds, driver, Path(d), lambda: driver.now, lambda n: None)
                bench.run(*args)
                self.assertNotIn(100 + bench.WAN[1][2], driver.deadlines)
                self.assertEqual(max(driver.deadlines), 100 + seconds)
                with self.assertRaises(FileExistsError):
                    bench.run(*args)

    def test_abort(self):
        for error in (ConnectionError, KeyboardInterrupt):
            with tempfile.TemporaryDirectory() as d:
                driver = Driver()
                driver.error = error()
                with self.assertRaises(error):
                    bench.run(manifest(), 600, driver, Path(d), lambda: driver.now)
                self.assertTrue(driver.closed)
                self.assertTrue(json.loads((Path(d)/"cleanup.json").read_text())["closed"])

    def test_stats(self):
        self.assertIsNone(bench.delta(20, 2))
        self.assertIsNone(bench.throughput([0]*4, 20, 0, 1)["cpu_s_gib"])
        self.assertEqual(bench.throughput([1, 1, 1, 0], 1, 1, None)["jain"], .75)
        self.assertEqual(bench.percentile([1, 3, 2], .50), 2)
        udp = bench.udp_summary([dict(planned=10000, received=x) for x in [9855]*20 + [0]*3])
        self.assertEqual(udp["zero"], 3)
        self.assertEqual(round(udp["success"]*100, 2), 85.70)

    def test_block_sequence_and_checksum(self):
        class Endpoint:
            def __init__(self, data):
                self.data = data
                self.closed = False

            def settimeout(self, value):
                pass

            def sendall(self, packet):
                self.header = struct.unpack("!cII", packet)

            def recv(self, n):
                part, self.data = self.data[:n], self.data[n:]
                return part

            def close(self):
                self.closed = True

        blocks = traffic.blocks(271)
        for data, size in [(b"".join(blocks[:16]), 1048576), (blocks[0][:-1], 0)]:
            conn = Endpoint(data)
            stats = traffic.transfer(lambda _: conn, 271, blocks, "download", 5, 1)
            self.assertEqual(conn.header, (b"D", 271, 16))
            self.assertTrue(conn.closed)
            self.assertEqual(stats["flows"], [size])
        with self.assertRaises(ValueError):
            traffic.transfer(lambda _: Endpoint(blocks[1]), 271, blocks, "download", 5, 1)

    def test_denominator_includes_setup_failures(self):
        with patch.object(socket, "socket", side_effect=OSError()):
            r = traffic.udp_round(8080, None, None, 256, 100, 1)
        self.assertTrue(r["initFailed"])
        self.assertEqual(bench.udp_summary([r]), dict(planned=100, zero=1, success=0))
