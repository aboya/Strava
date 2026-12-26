"""Read structured diagnostics from a Stride debug build over an ordered ADB broadcast."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def probe(cmd, entity=None, *, peer=None, time=None, offset=None, sports=None, source=None, viewport=None,
          tab=None, tracks=None, query=None, start=None, end=None, lane=None, map=None):
    sdk = Path(os.environ.get("ANDROID_HOME", r"D:\ProgramData\AndroidStudioSDK"))
    adb = sdk / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
    args = [str(adb) if adb.is_file() else "adb", "shell", "am", "broadcast", "--user", "0",
            "-n", "dev.stride.reader/.ProbeReceiver"]
    for key, value in dict(cmd=cmd, id=entity, peer=peer, time=time, offset=offset, sports=sports,
                           source=source, viewport=viewport, tab=tab, tracks=tracks, start=start, end=end, lane=lane, map=map,
                           query=query.encode("utf-8").hex() if query else None).items():
        if value is not None:
            if not re.fullmatch(r"[a-z0-9_:,][a-z0-9_:,-]*", str(value)):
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
    parser.add_argument("cmd", choices=["refactor", "activity", "streams", "athlete", "flyby", "labels", "week", "calendar",
                                        "layout", "charts", "store", "segments", "mapsegment", "routes", "star", "mappopup", "media", "routegpx", "effortgpx",
                                        "activitygpx", "originalfile", "splits", "attempts", "matched", "network", "vpnroute", "mapykey", "record", "recordrun", "recordlog", "imucheck", "sensorlink", "recordreplay", "trackcompass", "stadium", "tracksmooth", "tracklaps", "croptrack", "uploadtrack", "manual", "editactions", "challenge", "clubs", "club", "mentions", "report", "companions", "profilesettings", "gear", "notifications", "comments", "feed", "training", "page", "sports"])
    parser.add_argument("entity", nargs="?", help="activity, athlete, segment or route ID, year for calendar")
    parser.add_argument("--sports", help="week filter (run,ride,walk) or one sport for layout, charts, routes, mapsegment or manual, a VPN kind for vpnroute")
    parser.add_argument("--tab", choices=["starred", "created", "hidden"], help="segments tab")
    parser.add_argument("--tracks", type=int, help="segments to load on the map from offset (0 to 20)")
    parser.add_argument("--query", help="routes: filter by name")
    parser.add_argument("--source", choices=["storage", "page", "edit", "map", "top10", "send", "copy", "file", "filesend", "auto", "gps", "fused", "random", "public", "mine", "following", "start", "run", "indoor", "pause", "resume", "last", "lane", "stop", "discard"],
                        help="refactor: storage for a temporary MediaStore FIT. store: page or edit. layout: map for a known route. mapsegment: top10 for personal top 10. uploadtrack/manual: send to submit. star/profilesettings: send a change and undo it. recordreplay: auto, gps or fused. tracksmooth/tracklaps: send to rewrite the file. feed: following or mine. sensorlink: random or public address. recordrun: start, indoor (start without GPS), pause, resume, last, stop or discard its own test recording")
    parser.add_argument("--peer", help="segment ID for effortgpx or attempts, activity ID for star, Flyby, recordreplay, trackcompass or stadium (the same run from a watch)")
    parser.add_argument("--lane", help="stadium/recordrun: stadium and lane, e.g. m400_1 or m200_4; stadium also takes changes, m400_1,4:600 is lane 4 after 600 s")
    parser.add_argument("--map", choices=["mapy", "base", "none"], help="stadium: the map to put the lane on, default is the one of the settings")
    parser.add_argument("--time", help="Flyby clock on the phone, or seconds from each start for attempts, HH:MM:SS")
    parser.add_argument("--viewport", help="labels: map width x height in dp (default 400x700)")
    parser.add_argument("--offset", type=int, help="first sample, participant or effort index (zero-based)")
    parser.add_argument("--start", type=int, help="croptrack: first kept point index (default drops a tenth)")
    parser.add_argument("--end", type=int, help="croptrack: last kept point index (default drops a tenth)")
    options = vars(parser.parse_args())
    if options["cmd"] not in ("mentions", "comments", "sports") and (options["entity"] is None) != (options["cmd"] in ("refactor", "week", "segments", "routes", "network", "vpnroute", "mapykey", "record", "recordrun", "recordlog", "imucheck", "sensorlink", "recordreplay", "trackcompass", "stadium", "tracksmooth", "tracklaps", "croptrack", "uploadtrack", "manual", "clubs", "profilesettings", "gear", "notifications", "feed", "training")):
        parser.error("Provide an ID or year for every command except refactor, week, segments, routes, network, vpnroute, mapykey, record, recordlog, imucheck, sensorlink, recordreplay, trackcompass, stadium, tracksmooth, tracklaps, croptrack, uploadtrack, manual, clubs, mentions, comments, profilesettings, gear, notifications, feed and training")
    try:
        result = probe(**options)
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
    print(json.dumps(result, indent=2))
