"""Loopback application layer for the WAN adapter. No tunnel or crypto implementation."""
import concurrent.futures as futures
import hashlib
import json
import math
import os
import re
import socket
import socketserver
import struct
import threading
import time

BLOCK = 65536
now = time.monotonic
LOOP = "127.0.0.1"
WINDOW_MODES = {"download": b"d", "upload": b"u", "four": b"f"}
_output_lock = threading.Lock()


def listeners_ready(text, required):
    """Match all (protocol, local port, owner PID) triples in one ss -Hlnutp snapshot."""
    pending = {(proto, str(port), str(pid)) for proto, port, pid in required}
    if not pending:
        return False
    for line in text.splitlines():
        fields = line.split(None, 6)
        if len(fields) != 7 or (fields[0], fields[1]) not in (("tcp", "LISTEN"), ("udp", "UNCONN")):
            continue
        port = fields[4].rpartition(":")[2]
        for pid in re.findall(r"\bpid=(\d+)(?=[,)\s]|$)", fields[6]):
            pending.discard((fields[0], port, pid))
        if not pending:
            return True
    return False


def blocks(seed):
    return [struct.pack("!I", i) + hashlib.shake_256(struct.pack("!II", seed, i)).digest(BLOCK-4)
            for i in range(192)]


def read(conn, n):
    data = bytearray()
    while len(data) < n:
        chunk = conn.recv(n-len(data))
        if not chunk:
            raise EOFError()
        data.extend(chunk)
    return data


class Sink(socketserver.BaseRequestHandler):
    def handle(self):
        conn = self.request
        conn.settimeout(8)
        try:
            mode, seed, count = struct.unpack("!cII", read(conn, 9))
            if seed != self.server.seed:
                return
            if mode in WINDOW_MODES.values():
                begin, end = struct.unpack("!dd", read(conn, 16))
                direction = next(k for k, v in WINDOW_MODES.items() if v == mode)
                flow = _WindowFlow(direction, count, begin, end, receiver=direction == "upload")
                flow.stream(conn, self.server.data)
                return
            if not 0 < count <= 192:
                return
            for i in range(count):
                if mode == b"D":
                    conn.sendall(self.server.data[i])
                elif mode == b"U":
                    if read(conn, BLOCK) != self.server.data[i]:
                        conn.sendall(b"FAIL")
                        print("CORRUPT", flush=True)
                        return
                    conn.sendall(struct.pack("!I", i))
                else:
                    return
        except (EOFError, OSError):
            pass


def serve(seed, port):
    class Server(socketserver.ThreadingTCPServer):
        allow_reuse_address = True
        daemon_threads = True
    with Server((LOOP, port), Sink) as server:
        server.seed, server.data = seed, blocks(seed)
        server.serve_forever()


def _block(data, seq):
    # Recycle the deterministic payload, never its sequence number.
    if seq < len(data):
        return data[seq]
    block = bytearray(data[seq % len(data)])
    struct.pack_into("!I", block, 0, seq)
    return block


class _WindowFlow:
    def __init__(self, direction, index, begin, end, receiver):
        if not (begin < end <= now() + 600 and end - begin <= 600
                and 0 <= index < (4 if direction == "four" else 1)):
            raise ValueError("invalid flow window")
        self.direction, self.index = direction, index
        self.begin, self.end, self.receiver = begin, end, receiver
        self.warm = self.measured = 0
        self.done = threading.Event()

    def report(self, kind, error=None):
        stamp = now()
        row = dict(kind=kind, stamp=stamp, begin=self.begin, end=self.end,
                   direction=self.direction, flow=self.index, bytes=self.measured,
                   warmBytes=self.warm, error=error, elapsed=max(0, min(stamp, self.end)-self.begin))
        with _output_lock:
            print(json.dumps(row), flush=True)

    def monitor(self, raw):
        tick = self.begin + max(1, math.floor(now()-self.begin)+1) if self.receiver else self.end
        while not self.done.wait(max(0, min(tick, self.end) - now())):
            if now() >= self.end:
                # An SS frame may require several recv() calls. A per-call timeout
                # alone cannot stop such a read at the absolute window boundary.
                try:
                    raw.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                return
            self.report("progress")
            tick += 1

    def receive(self, conn, expected):
        if read(conn, BLOCK) != expected:
            raise ValueError("CORRUPT")
        stamp = now()
        if stamp < self.begin:
            self.warm += BLOCK
        elif stamp < self.end:
            self.measured += BLOCK

    def finish(self, error):
        if self.receiver:
            self.report("verified", error)
        elif error:
            self.report("send_error", error)

    def stream(self, conn, data, header=None):
        raw = getattr(conn, "sock", conn)
        watcher = threading.Thread(target=self.monitor, args=(raw,), daemon=True)
        watcher.start()
        error = None
        try:
            raw.settimeout(max(.001, self.end-now()))
            if header and now() < self.end:
                conn.sendall(header)
            seq = 0
            while now() < self.end:
                block = _block(data, seq)
                if self.receiver:
                    self.receive(conn, block)
                else:
                    conn.sendall(block)
                seq += 1
        except (OSError, EOFError, RuntimeError) as exc:
            if now() < self.end:
                error = type(exc).__name__
        except ValueError:
            error = "CORRUPT"
            raise
        except Exception as exc:
            error = type(exc).__name__
            raise
        finally:
            self.done.set()
            watcher.join()
            self.finish(error)


def window(open_stream, seed, data, direction, begin, end, server_offset):
    """Connect immediately, warm the same streams, then count verified bytes in [begin, end).

    Times are absolute client monotonic seconds. server_offset = server clock - client clock.
    The receiving process emits one JSON line per second and one final record per flow.
    """
    mode = WINDOW_MODES[direction]
    if not math.isfinite(server_offset):
        raise ValueError("invalid server clock offset")

    def run(index):
        flow = _WindowFlow(direction, index, begin, end, receiver=direction != "upload")
        left = end - now()
        if left <= 0:
            flow.finish("missed")
            return
        try:
            conn = open_stream(min(5, left))
        except (OSError, EOFError, RuntimeError) as exc:
            flow.finish(type(exc).__name__)
            return
        try:
            header = struct.pack("!cIIdd", mode, seed, index, begin+server_offset, end+server_offset)
            flow.stream(conn, data, header)
        finally:
            conn.close()

    if direction == "four":
        with futures.ThreadPoolExecutor(4) as pool:
            list(pool.map(run, range(4)))
    else:
        run(0)


def transfer(open_stream, seed, data, direction, seconds, mb=None):
    start = now()
    end = start + seconds
    count = 4 if direction == "four" else 2 if direction == "two" else 1
    upload = direction == "upload"
    chunks = 16 * (mb or (6 if upload else 12 // count))
    totals, errors = [0]*count, [None]*count
    stopped = threading.Event()

    def send(conn):
        try:
            for i in range(chunks):
                if stopped.is_set() or now() >= end:
                    return
                conn.sendall(data[i])
        except OSError:
            pass

    def stream(j):
        while not stopped.is_set() and now() < end:
            conn = None
            try:
                conn = open_stream(min(5, end-now()))
                raw = getattr(conn, "sock", conn)
                raw.settimeout(max(.001, end-now()))
                conn.sendall(struct.pack("!cII", b"U" if upload else b"D", seed, chunks))
                if upload:
                    threading.Thread(target=send, args=(conn,), daemon=True).start()
                for i in range(chunks):
                    if now() >= end:
                        return
                    raw.settimeout(max(.001, end-now()))
                    if upload:
                        ok = read(conn, 4) == struct.pack("!I", i)
                    else:
                        ok = read(conn, BLOCK) == data[i]
                    if not ok:
                        stopped.set()
                        raise ValueError("corrupt block")
                    if now() <= end:
                        totals[j] += BLOCK
                if mb:
                    return
            except (OSError, EOFError, RuntimeError) as exc:
                errors[j] = type(exc).__name__ if now() < end - .01 else "cutoff"
                return
            finally:
                if conn:
                    conn.close()

    with futures.ThreadPoolExecutor(count) as pool:
        list(pool.map(stream, range(count)))
    return dict(direction=direction, flows=totals, seconds=min(seconds, now()-start) if mb else seconds,
                errors=errors, complete=[n == chunks*BLOCK for n in totals] if mb else None)


def udp_round(port, encode, decode, size, count, deadline, interval=.01):
    if type(interval) not in (int, float) or not math.isfinite(interval) or interval <= 0:
        raise ValueError("UDP interval must be positive and finite")
    result = dict(size=size, planned=count, sent=0, received=0, duplicate=0, reordered=0,
                  late=0, invalid=0, initFailed=True, rtt=[])
    ident = os.urandom(8)
    pad = os.urandom(size-12)
    sent, seen = {}, set()
    peer = (LOOP, port)

    def drain(until):
        while now() < until and len(seen) < count:
            sock.settimeout(max(.0001, until-now()))
            try:
                packet, source = sock.recvfrom(65535)
            except socket.timeout:
                break
            payload = decode(packet)
            t = now()
            if t > deadline:
                result["late"] += 1
            elif source != peer or len(payload) != size or payload[:8] != ident or payload[12:] != pad:
                result["invalid"] += 1
            else:
                seq = struct.unpack("!I", payload[8:12])[0]
                if seq not in sent:
                    result["invalid"] += 1
                elif seq in seen:
                    result["duplicate"] += 1
                else:
                    result["reordered"] += int(seq < max(seen, default=-1))
                    seen.add(seq)
                    result["rtt"].append((t-sent[seq])*1000)

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.bind((LOOP, 0))
            result["initFailed"] = False
            for seq in range(count):
                if now() >= deadline:
                    break
                packet = encode(ident + struct.pack("!I", seq) + pad)
                t = now()
                if sock.sendto(packet, peer) == len(packet):
                    sent[seq] = t
                drain(min(t+interval, deadline))
            deadline = min(now()+2, deadline)
            drain(deadline)
    except OSError as exc:
        result["error"] = type(exc).__name__
    result.update(sent=len(sent), received=len(seen))
    return result
