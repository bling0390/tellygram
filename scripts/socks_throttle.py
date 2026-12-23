#!/usr/bin/env python3
"""Transparent TCP relay (SOCKS5 pass-through) with a runtime-adjustable byte rate.

Usage: python3 socks_throttle.py [listen_port] [upstream_port] [rate_file]
The rate file contains bytes/second; 0 or missing means unlimited.
"""
import os
import pathlib
import socket
import sys
import threading
import time

LISTEN_PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 7891
UPSTREAM_PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 7890
RATE_FILE = sys.argv[3] if len(sys.argv) > 3 else "/tmp/tvgram_throttle_rate"


def rate():
    try:
        return float(pathlib.Path(RATE_FILE).read_text().strip())
    except Exception:
        return 0.0


def pump(src, dst):
    try:
        while True:
            data = src.recv(16384)
            if not data:
                break
            dst.sendall(data)
            r = rate()
            if r > 0:
                time.sleep(len(data) / r)
    except OSError:
        pass
    finally:
        for s in (src, dst):
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def handle(client):
    try:
        upstream = socket.create_connection(("127.0.0.1", UPSTREAM_PORT), timeout=10)
    except OSError:
        client.close()
        return
    threading.Thread(target=pump, args=(client, upstream), daemon=True).start()
    threading.Thread(target=pump, args=(upstream, client), daemon=True).start()


def main():
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", LISTEN_PORT))
    srv.listen(64)
    print(f"throttle proxy listening on 127.0.0.1:{LISTEN_PORT} -> 127.0.0.1:{UPSTREAM_PORT}", flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle, args=(client,), daemon=True).start()


if __name__ == "__main__":
    main()
