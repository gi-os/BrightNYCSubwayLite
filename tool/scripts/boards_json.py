#!/usr/bin/env python3
"""Reference reader for the three JSON departure sources. Standard library only.

    python3 tool/scripts/boards_json.py path "Journal Square"
    python3 tool/scripts/boards_json.py phl  "Suburban Station"
    python3 tool/scripts/boards_json.py bart "Embarcadero"
    python3 tool/scripts/boards_json.py all                      (three stations per system)

It reads the saved responses in tool/src/test/resources/cities/<system>/ and the station
files in tool/src/main/assets/, and follows the recipes for each source exactly. The tool's
own readers (data/BoardJson.kt) are tested against what this prints: see boards_expected.py. "now" is the time the saved response was made (printed), so minutes are
as they would have been on the board at that moment.

A board row: (platform id, side N/S, route label, destination, arrival epoch seconds, train id or "").
"""
import json
import os
import re
import sys
from datetime import datetime, timezone
from zoneinfo import ZoneInfo

HERE = os.path.dirname(os.path.abspath(__file__))
EAST = ZoneInfo("America/New_York")
WEST = ZoneInfo("America/Los_Angeles")


ASSETS = os.path.join(HERE, "..", "src", "main", "assets")
RESPONSES = os.path.join(HERE, "..", "src", "test", "resources", "cities")
SAVED = {
    "feeds/path-ridepath.json": "path/ridepath.json",
    "feeds/phl-arrivals-all.json": "phl/arrivals-all.json",
    "feeds/bart-etd-all.json": "bart/etd-all.json",
}


def load(name):
    path = os.path.join(RESPONSES, SAVED[name]) if name in SAVED else os.path.join(ASSETS, name)
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def find_station(data, query):
    q = query.lower()
    hits = [s for s in data["stations"] if s["name"].lower() == q]
    hits = hits or [s for s in data["stations"] if q in s["name"].lower() or q in [a.lower() for a in s.get("aka", [])]]
    if not hits:
        sys.exit("no station matching %r" % query)
    return hits[0]


# ---------------------------------------------------------------- PATH
def path_rows(stations, feed, code):
    """One call returns every station. Recipe: JSON-APIS.md, PATH."""
    colors = stations["colors"]
    plat = stations["stops"][code]
    rows = []
    for res in feed["results"]:
        if res["consideredStation"] != code:
            continue
        for dest in res["destinations"]:
            side = {"ToNY": "N", "ToNJ": "S"}[dest["label"]]
            for m in dest["messages"]:
                label = colors.get(m["lineColor"].upper() + "|" + m["target"]) or colors[m["lineColor"].upper()]
                # secondsToArrival counts from this message's own lastUpdated, not from "now"
                asof = datetime.fromisoformat(m["lastUpdated"])
                epoch = int(asof.timestamp()) + int(m["secondsToArrival"])
                rows.append((plat, side, label, m["headSign"], epoch, ""))
    return rows


def board_path(query):
    st = load("stations-path.json")
    feed = load("feeds/path-ridepath.json")
    s = find_station(st, query)
    code = next(c for c, p in st["stops"].items() if p == s["platforms"][0]["stop"])
    now = max(int(datetime.fromisoformat(m["lastUpdated"]).timestamp())
              for r in feed["results"] for d in r["destinations"] for m in d["messages"])
    return s, path_rows(st, feed, code), now


# ---------------------------------------------------------------- SEPTA
def phl_rows(stations, reply, api_name):
    """One call per station. Recipe: JSON-APIS.md, SEPTA."""
    plat = stations["stops"][api_name]
    lines = stations["lines"]
    rows = []
    key = next(iter(reply))                    # "<Station> Departures: <date>, <time UTC>"
    for block in reply[key]:
        if not isinstance(block, dict):        # an empty side is written []
            continue
        for dirname, trains in block.items():
            side = "N" if dirname == "Northbound" else "S"
            for a in trains:
                m = re.match(r"(\d+) min", a["status"])
                late = int(m.group(1)) if m else 0            # "On Time" = 0
                local = datetime.strptime(a["depart_time"][:19], "%Y-%m-%d %H:%M:%S").replace(tzinfo=EAST)
                epoch = int(local.timestamp()) + late * 60     # times are scheduled; status is the delay
                rows.append((plat, side, lines.get(a["line"], a["line"]), a["destination"], epoch, a["train_id"]))
    return rows


def phl_reply_time(reply):
    key = next(iter(reply))
    t = key.split("Departures:")[1].strip()                    # "December 4, 2026, 4:12 am" (UTC)
    return int(datetime.strptime(t, "%B %d, %Y, %I:%M %p").replace(tzinfo=timezone.utc).timestamp())


def board_phl(query):
    st = load("stations-phl.json")
    allr = load("feeds/phl-arrivals-all.json")
    s = find_station(st, query)
    api = next(a for a, p in st["stops"].items() if p == s["platforms"][0]["stop"])
    reply = allr[api]
    return s, phl_rows(st, reply, api), phl_reply_time(reply)


# ---------------------------------------------------------------- BART
def bart_rows(stations, feed, abbr):
    """One call (orig=ALL) returns every station. Recipe: JSON-APIS.md, BART."""
    root = feed["root"]
    now = int(datetime.strptime(root["date"] + " " + root["time"][:11], "%m/%d/%Y %I:%M:%S %p")
              .replace(tzinfo=WEST).timestamp())
    tab = stations["stops_etd"][abbr]
    rows = []
    for stn in root["station"]:
        if stn["abbr"] != abbr:
            continue
        for etd in stn.get("etd", []):
            for e in etd["estimate"]:
                label = stations["colors_etd"][e["color"]]
                plat = tab if isinstance(tab, str) else tab[label]
                side = "N" if e["direction"] == "South" else "S"     # N = GTFS direction_id 1 = "South"
                mins = 0 if e["minutes"] == "Leaving" else int(e["minutes"])
                rows.append((plat, side, label, etd["destination"], now + mins * 60, ""))
    return rows, now


def board_bart(query):
    st = load("stations-bart.json")
    feed = load("feeds/bart-etd-all.json")
    s = find_station(st, query)
    rows, now = bart_rows(st, feed, s["id"])
    return s, rows, now


# ---------------------------------------------------------------- output
def show(system, query):
    s, rows, now = {"path": board_path, "phl": board_phl, "bart": board_bart}[system](query)
    when = datetime.fromtimestamp(now, EAST if system != "bart" else WEST).strftime("%H:%M:%S %Z")
    print("== %s: %s (snapshot %s)" % (system, s["name"], when))
    for p in s["platforms"]:
        for side in ("N", "S"):
            word = p["n"] if side == "N" else p["s"]
            mine = sorted((r for r in rows if r[0] == p["stop"] and r[1] == side), key=lambda r: r[4])
            body = "; ".join("%s to %s %d min%s" % (r[2], r[3], max(0, round((r[4] - now) / 60)),
                                                    " #" + r[5] if r[5] else "") for r in mine[:5])
            print("  %s | %s (%s) | %s" % (p["stop"], word or "(blank sign)", side, body or "no trains"))


SAMPLES = {"path": ["Journal Square", "Hoboken", "14th Street"],
           "phl": ["Suburban Station", "Paoli", "Lansdale"],
           "bart": ["Embarcadero", "MacArthur", "Downtown Berkeley"]}

if __name__ == "__main__":
    if sys.argv[1:2] == ["all"]:
        for sysname, names in SAMPLES.items():
            for n in names:
                show(sysname, n)
    elif len(sys.argv) == 3 and sys.argv[1] in SAMPLES:
        show(sys.argv[1], sys.argv[2])
    else:
        sys.exit(__doc__)
