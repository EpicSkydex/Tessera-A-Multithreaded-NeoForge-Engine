"""Minimal Minecraft RCON client.

Protocol: little-endian int32 length (excluding itself), request id, type, then a
NUL-terminated body and one padding NUL. Types: 3 login, 2 command, 0 response.

Port and password are read from the sandbox server.properties rather than passed in, so a
run cannot be pointed at a server that is not the one under test.
"""

import socket
import struct
import time
import sys
import os

# Which server this harness talks to. The clean room and the ATM10 sandbox run on different ports
# with different passwords, and reading them from the wrong server.properties is how an evening gets
# spent measuring a server nobody is on.
SANDBOX = os.environ.get("TESSERA_SERVER", r"C:\Users\Admin\Desktop\TESSERA_TEST_ENV")


def server_properties(path=None):
    props = {}
    with open(os.path.join(path or SANDBOX, "server.properties"), encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, _, value = line.partition("=")
                props[key.strip()] = value.strip()
    return props


class Rcon:
    def __init__(self, host="127.0.0.1", port=None, password=None, timeout=30.0):
        props = server_properties()
        self.host = host
        self.port = int(port if port is not None else props.get("rcon.port", 25575))
        self.password = password if password is not None else props.get("rcon.password", "")
        self.timeout = timeout
        self.sock = None
        self._id = 0

    # --- wire ---------------------------------------------------------------------------

    def _send(self, packet_type, body):
        self._id += 1
        payload = struct.pack("<ii", self._id, packet_type) + body.encode("utf-8") + b"\x00\x00"
        self.sock.sendall(struct.pack("<i", len(payload)) + payload)
        return self._id

    def _recv_exact(self, count):
        buffer = b""
        while len(buffer) < count:
            chunk = self.sock.recv(count - len(buffer))
            if not chunk:
                raise ConnectionError("rcon closed the connection")
            buffer += chunk
        return buffer

    def _recv(self):
        (length,) = struct.unpack("<i", self._recv_exact(4))
        payload = self._recv_exact(length)
        request_id, packet_type = struct.unpack("<ii", payload[:8])
        return request_id, packet_type, payload[8:-2].decode("utf-8", "replace")

    # --- session ------------------------------------------------------------------------

    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(self.timeout)
        sent = self._send(3, self.password)
        request_id, _, _ = self._recv()
        if request_id == -1:
            raise PermissionError("rcon rejected the password from server.properties")
        assert request_id == sent
        return self

    def close(self):
        if self.sock:
            self.sock.close()
            self.sock = None

    def __enter__(self):
        return self.connect()

    def __exit__(self, *_):
        self.close()

    def command(self, text):
        sent = self._send(2, text)
        parts = []
        while True:
            request_id, _, body = self._recv()
            if request_id != sent:
                continue
            parts.append(body)
            # A reply longer than 4096 bytes arrives split. Anything shorter is complete, and
            # waiting for a second packet that never comes would hang the harness.
            if len(body) < 4000:
                break
        return "".join(parts)


def wait_for_rcon(attempts=180, delay=5.0):
    """Blocks until the server answers, so a harness cannot race a 451-mod boot."""
    for attempt in range(attempts):
        try:
            with Rcon() as rcon:
                rcon.command("list")
                return True
        except Exception as exc:  # noqa: BLE001 - any failure here means "not up yet"
            if attempt % 6 == 0:
                print(f"  waiting for rcon ({type(exc).__name__}) ...", flush=True)
            time.sleep(delay)
    return False


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--wait":
        sys.exit(0 if wait_for_rcon() else 1)
    with Rcon() as rcon:
        for argument in sys.argv[1:]:
            print(rcon.command(argument))
