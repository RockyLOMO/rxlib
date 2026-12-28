import json
import io
import socket
import struct
import threading
from contextlib import redirect_stdout
from types import SimpleNamespace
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
    def test_proxy_and_sink_must_both_listen_with_their_own_pids(self):
        required = [("udp", 18445, 123), ("tcp", 18080, 456)]
        proxy = 'udp UNCONN 0 0 [::]:18445 [::]:* users:(("hy2",pid=123,fd=6))\n'
        sink = 'tcp LISTEN 0 5 127.0.0.1:18080 0.0.0.0:* users:(("python3",pid=456,fd=4))'
        self.assertFalse(traffic.listeners_ready(proxy, iter(required)))
        self.assertFalse(traffic.listeners_ready(proxy + sink, iter(())))
        self.assertFalse(traffic.listeners_ready("", required))
        self.assertTrue(traffic.listeners_ready("\n" + proxy + sink, iter(required)))
        shared = sink.replace('(("python3"', '(("parent",pid=789,fd=4),("python3"')
        self.assertTrue(traffic.listeners_ready(proxy + shared, required + [("tcp", 18080, 789)]))
        for wrong in (sink.replace("456", "123"), sink.replace("456", "4567"),
                      sink.replace("18080", "8080").replace("0.0.0.0:*", "0.0.0.0:18080"),
                      sink.replace("tcp LISTEN", "udp UNCONN"), sink.replace("LISTEN", "ESTAB")):
            self.assertFalse(traffic.listeners_ready(proxy + wrong, required), wrong)
        self.assertFalse(traffic.listeners_ready(proxy.replace("UNCONN", "ESTAB") + sink, required))
        self.assertFalse(traffic.listeners_ready(sink, [("tcp", 8080, 456)]))

    def test_four_uses_direct_only_and_reserves_drain(self):
        m = dict(manifest(), schedule="four", upstreams={"direct": ["one"]})
        self.assertEqual(bench.validate(m, 600), (
            ("OLD", "direct", 165), ("BASE", "direct", 330), ("FIX", "direct", 495),
            ("H", "direct", 585), ("drain", "none", 600)))

    def test_game_direct_only_budget_and_drain(self):
        m = dict(manifest(), schedule="game", budget=300, upstreams={"direct": ["one"]})
        del m["artifacts"]["OLD"]
        self.assertEqual(bench.validate(m, 300), (
            ("BASE", "direct", 112), ("H", "direct", 180), ("FIX", "direct", 292),
            ("drain", "none", 300)))
        for invalid, limit in ((m, 301), (dict(m, budget=600), 300),
                               (dict(m, upstreams={"direct": ["one", "two"]}), 300)):
            with self.assertRaises(ValueError):
                bench.validate(invalid, limit)
        with tempfile.TemporaryDirectory() as d:
            driver = Driver()
            bench.run(m, 300, driver, Path(d), lambda: driver.now, lambda _: None)
            # The simulated first-slot overrun skips H without extending FIX or drain.
            self.assertEqual(driver.deadlines, [212, 392, 400])
            self.assertTrue(driver.closed)

    def test_compare_adds_no_historical_dependencies(self):
        m = dict(manifest(), schedule="compare", profile="weak", upstreams={"direct": ["one"]})
        del m["artifacts"]["OLD"]
        self.assertEqual(bench.validate(m, 600), bench.COMPARE)
        self.assertEqual(bench.validate(manifest(), 600), bench.WAN)
        for invalid in (dict(m, schedule="other"), dict(m, budget=601),
                        dict(m, upstreams={"direct": ["one", "two"]})):
            with self.assertRaises(ValueError):
                bench.validate(invalid, 600)
        with tempfile.TemporaryDirectory() as d:
            driver = Driver()
            args = (m, 600, driver, Path(d), lambda: driver.now, lambda _: None)
            bench.run(*args)
            self.assertEqual(driver.deadlines, [305, 480, 685, 700])
            events = [json.loads(line) for line in (Path(d)/"events.jsonl").read_text().splitlines()]
            self.assertEqual([r["version"] for r in events if r["event"] == "start"], ["BASE", "H", "FIX", "drain"])
            with self.assertRaises(FileExistsError):
                bench.run(*args)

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

    def test_udp_interval_deadline_and_echo_rtt(self):
        for interval in (0, -.01, True, float("inf"), float("nan")):
            with self.assertRaises(ValueError):
                traffic.udp_round(8080, None, None, 256, 3, 1, interval)

        def send(packet, peer):
            sent.append(clock)
            pending.append((packet, peer))
            return len(packet)

        def receive(_):
            nonlocal clock
            if pending:
                clock += delay
                return pending.pop()
            clock += sock.settimeout.call_args[0][0]
            raise socket.timeout()

        for options, delay, expected in (({}, .003, [0, .01, .02]), ({"interval": .02}, .003, [0, .02]),
                                         ({"interval": .0001}, .0001, [0, .0001, .0002])):
            clock, sent, pending = 0, [], []
            with patch.object(traffic, "now", lambda: clock), patch.object(socket, "socket") as factory:
                sock = factory.return_value.__enter__.return_value
                sock.sendto.side_effect = send
                sock.recvfrom.side_effect = receive
                result = traffic.udp_round(8080, bytes, bytes, 256, 3, .025, **options)
            self.assertEqual(len(sent), len(expected))
            for actual, planned in zip(sent, expected):
                self.assertAlmostEqual(actual, planned)
            self.assertEqual((result["planned"], result["sent"], result["received"]), (3, len(sent), len(sent)))
            self.assertEqual(len(result["rtt"]), len(sent))
            for rtt in result["rtt"]:
                self.assertAlmostEqual(rtt, delay*1000)


class Stream:
    """In-memory tunnel that can stall until the deadline watchdog unblocks it."""
    def __init__(self, data=b"", stall=False):
        self.data = io.BytesIO(data)
        self.sent = []
        self.closed = False
        self.stall = stall
        self.stop = threading.Event()

    def settimeout(self, seconds):
        self.timeout = seconds

    def recv(self, n):
        data = self.data.read(n)
        if not data and self.stall:
            self.stop.wait(3)
        return data

    def sendall(self, data):
        if len(self.sent) == 3:
            raise OSError("disconnected")
        self.sent.append(data)

    def shutdown(self, how):
        self.stop.set()

    def close(self):
        self.closed = True


class WindowTest(unittest.TestCase):
    data = [bytes(traffic.BLOCK)]

    def test_half_open_receiver_window_and_non_repeating_sequence(self):
        block = self.data[0]
        stream = Stream(block * 5)
        with patch.object(traffic, "now", side_effect=[9, 9.99, 10, 10.99, 11]):
            flow = traffic._WindowFlow("upload", 0, 10, 11, True)
            for _ in range(4):
                flow.receive(stream, block)
            self.assertEqual((flow.warm, flow.measured), (traffic.BLOCK, 2*traffic.BLOCK))
            with self.assertRaisesRegex(ValueError, "CORRUPT"):
                flow.receive(stream, traffic._block(self.data, 1))

    def test_upload_sends_server_clock_and_never_uses_receipts(self):
        stream = Stream()
        start = traffic.now()
        with redirect_stdout(io.StringIO()) as out:
            traffic.window(lambda _: stream, 274, self.data, "upload", start, start+2, 100)
        self.assertEqual(struct.unpack("!cIIdd", stream.sent[0]), (b"u", 274, 0, start+100, start+102))
        self.assertEqual(stream.sent[1:], [self.data[0], traffic._block(self.data, 1)])
        self.assertTrue(stream.closed)
        self.assertEqual(json.loads(out.getvalue())["kind"], "send_error")

    def test_sink_reports_progress_even_if_next_block_stalls(self):
        start = traffic.now()
        header = struct.pack("!cIIdd", b"u", 274, 0, start, start+1.15)
        stream = Stream(header + self.data[0] + b"partial", stall=True)
        with redirect_stdout(io.StringIO()) as out:
            traffic.Sink(stream, None, SimpleNamespace(seed=274, data=self.data))
        rows = [json.loads(r) for r in out.getvalue().splitlines()]
        self.assertTrue(stream.stop.is_set())
        self.assertEqual(stream.sent, [])
        self.assertEqual([r["kind"] for r in rows], ["progress", "verified"])
        for row in rows:
            self.assertEqual(row["bytes"], traffic.BLOCK)
            self.assertIsNone(row["error"])

    def test_four_reports_each_partial_flow_once_and_missed_window_never_opens(self):
        def opener(_):
            return Stream(self.data[0])
        start = traffic.now()
        with redirect_stdout(io.StringIO()) as out:
            traffic.window(opener, 274, self.data, "four", start, start+5, 0)
            traffic.window(lambda _: self.fail("late open"), 274, self.data, "download", start-2, start-1, 0)
        rows = [json.loads(r) for r in out.getvalue().splitlines()]
        self.assertEqual(sorted(r["flow"] for r in rows[:-1]), list(range(4)))
        self.assertTrue(all(r["kind"] == "verified" and r["bytes"] == traffic.BLOCK
                            and r["error"] == "EOFError" for r in rows[:-1]))
        self.assertEqual(rows[-1]["error"], "missed")
