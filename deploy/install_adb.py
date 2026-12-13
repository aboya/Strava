"""Fallback for Windows profiles where adb.exe cannot initialize."""
import socket
import sys
from pathlib import Path


def read_exact(sock, count):
    data = bytearray()
    while len(data) < count:
        block = sock.recv(count - len(data))
        if not block:
            raise ConnectionError("ADB disconnected")
        data.extend(block)
    return bytes(data)


def read_message(sock):
    return read_exact(sock, int(read_exact(sock, 4), 16)).decode()


def request(sock, service):
    data = service.encode()
    sock.sendall(f"{len(data):04x}".encode() + data)
    if read_exact(sock, 4) != b"OKAY":
        raise RuntimeError(read_message(sock))


def select_device(serial):
    with socket.create_connection(("127.0.0.1", 5037), timeout=5) as sock:
        request(sock, "host:devices")
        devices = read_message(sock)
    targets = [line.split()[0] for line in devices.splitlines() if line.strip().endswith("\tdevice")]
    if serial:
        targets = [name for name in targets if name == serial]
    if len(targets) != 1:
        raise RuntimeError("Select one authorized device by serial. ADB reports:\n" + devices)
    return targets[0]


def run(serial, command, payload=None):
    with socket.create_connection(("127.0.0.1", 5037), timeout=120) as sock:
        request(sock, "host:transport:" + serial)
        request(sock, command)
        if payload:
            sock.sendall(payload)
        with sock.makefile("rb") as stream:
            result = stream.read().decode(errors="replace").strip()
    print(result)
    return result


if __name__ == "__main__":
    try:
        device = select_device(sys.argv[2])
        apk = Path(sys.argv[1]).read_bytes()
        print("Target:", device)
        if "Success" not in run(device, f"exec:cmd package install -r --user 0 -S {len(apk)}", apk):
            raise RuntimeError("Installation failed")
        if "Status: ok" not in run(device, "shell:am start -W -n dev.stride.reader/.MainActivity"):
            raise RuntimeError("Launch failed")
    except (OSError, RuntimeError, ValueError) as error:
        sys.exit(f"ADB error: {error}")
