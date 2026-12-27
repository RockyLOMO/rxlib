"""Loopback application layer for the WAN adapter. No tunnel or crypto implementation."""
import concurrent.futures as futures
import hashlib
import os
import socket
import socketserver
import struct
import threading
import time

BLOCK = 65536
now = time.monotonic
LOOP = "127.0.0.1"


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
            if not 0 < count <= 192 or seed != self.server.seed:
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


def udp_round(port, encode, decode, size, count, deadline):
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
                drain(min(t+.01, deadline))
            deadline = min(now()+2, deadline)
            drain(deadline)
    except OSError as exc:
        result["error"] = type(exc).__name__
    result.update(sent=len(sent), received=len(seen))
    return result
