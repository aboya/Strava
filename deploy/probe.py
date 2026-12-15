"""Read structured diagnostics from a Stride debug build over an ordered ADB broadcast."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def probe(cmd, entity=None, *, peer=None, time=None, offset=None, sports=None, source=None):
    sdk = Path(os.environ.get("ANDROID_HOME", r"D:\ProgramData\AndroidStudioSDK"))
    adb = sdk / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
    args = [str(adb) if adb.is_file() else "adb", "shell", "am", "broadcast", "--user", "0",
            "-n", "dev.stride.reader/.ProbeReceiver"]
    for key, value in dict(cmd=cmd, id=entity, peer=peer, time=time, offset=offset, sports=sports, source=source).items():
        if value is not None:
            if not re.fullmatch(r"[a-z0-9_:,]+", str(value)):
                raise ValueError(f"Invalid argument {key}")
            args.extend(["--es", key, str(value)])
    output = subprocess.check_output(args, encoding="utf-8", timeout=65)
    match = re.search(r'Broadcast completed: result=(-?\d+), data="(.*)"', output)
    if not match:
        raise RuntimeError("No broadcast reply. Check the installed Stride debug build.")
    data = json.loads(match[2])
    if match[1] != "1":
        raise RuntimeError(data["error"])
    return data


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cmd", choices=["activity", "streams", "athlete", "flyby", "week", "calendar", "layout", "store"])
    parser.add_argument("entity", nargs="?", help="activity or athlete ID, year for calendar, omit for week")
    parser.add_argument("--sports", help="week filter (run,ride,walk) or one sport for layout")
    parser.add_argument("--source", choices=["page", "edit"], help="store: load the activity page or edit form first")
    parser.add_argument("--peer", help="other activity ID for Flyby")
    parser.add_argument("--time", help="Flyby clock on the phone, HH:MM:SS")
    parser.add_argument("--offset", type=int, help="first stream sample or participant (zero-based)")
    options = vars(parser.parse_args())
    if (options["entity"] is None) != (options["cmd"] == "week"):
        parser.error("Provide an ID or year for every command except week")
    try:
        result = probe(**options)
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
    print(json.dumps(result, indent=2))
