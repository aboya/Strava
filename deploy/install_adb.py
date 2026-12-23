"""Find a paired Wi-Fi device, or install via the running ADB server when adb.exe cannot start."""
import ipaddress
import socket
import subprocess
import sys
import time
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


def host(service):
    with socket.create_connection(("127.0.0.1", 5037), timeout=5) as sock:
        request(sock, "host:" + service)
        return read_message(sock)


# Wireless debugging and "adb tcpip 5555". A phone announcing both is one target, the first service wins.
SERVICES = ("_adb-tls-connect._tcp", "_adb._tcp")


def endpoints(services):
    found = {}
    for line in services.splitlines():
        parts = line.split()
        if len(parts) != 3 or parts[1].rstrip(".") not in SERVICES:
            continue
        address, _, port = parts[2].rpartition(":")
        try:
            ipaddress.ip_address(address.strip("[]"))
            if 0 < int(port) <= 65535:
                rank = SERVICES.index(parts[1].rstrip("."))
                found[address] = min(found.get(address, (rank, parts[2])), (rank, parts[2]))
        except ValueError:
            continue
    return {target for _, target in found.values()}


def discover(adb=None):
    def command(*args):
        if adb:
            return subprocess.check_output([adb, *args], timeout=15, text=True)
        return host(":".join(args))

    for attempt in range(6):
        if attempt:
            time.sleep(1)
        devices = command("devices")
        if any(line.endswith("\tdevice") for line in devices.splitlines()):
            return  # Do not connect additional devices or choose among multiple targets.
        targets = endpoints(command("mdns", "services"))
        if len(targets) > 1:
            raise RuntimeError("Several Wi-Fi devices discovered. Select one explicitly.")
        if targets:
            result = command("connect", targets.pop())
            for _ in range(10):
                time.sleep(0.5)
                if any(line.endswith("\tdevice") for line in command("devices").splitlines()):
                    return
            raise RuntimeError("Wi-Fi ADB connection failed: " + result.strip())
    raise RuntimeError("No paired Wi-Fi device found. Check wireless debugging or attach USB.")


def select_device(serial):
    if not serial:
        discover()
    devices = host("devices")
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
        if sys.argv[1] == "--discover":
            discover(sys.argv[2])
            sys.exit(0)
        device = select_device(sys.argv[2])
        apk = Path(sys.argv[1]).read_bytes()
        print("Target:", device)
        if "Success" not in run(device, f"exec:cmd package install -r --user 0 -S {len(apk)}", apk):
            raise RuntimeError("Installation failed")
        if "Status: ok" not in run(device, "shell:am start -W -n dev.stride.reader/.MainActivity"):
            raise RuntimeError("Launch failed")
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(f"ADB error: {error}")
