#!/usr/bin/env python3
"""Builds a city's station file (stations-<city>.json) from the agency's static GTFS.

    python3 tool/scripts/build_city.py boston

Standard library only. Writes tool/src/main/assets/stations-<city>.json, the station file
the city's picker entry (data/City.kt) names. Its static GTFS is downloaded once to
tool/scripts/gtfs/<city>/ (large, not committed). Output has the shape of the New York
stations.json plus a city id and two lookup tables the app's per-city adapter needs:

    {"city": ..., "stations": [...], "stops": {realtime stop_id: platform id},
     "routes": {GTFS route_id: label}}

Where every input comes from (all static GTFS, downloaded once to gtfs/<city>/):
  Boston  https://cdn.mbta.com/MBTA_GTFS.zip           (MBTA, all modes; we keep rail only)
  BART    https://www.bart.gov/dev/schedules/google_transit.zip

  routes.txt      which routes are rail rapid transit (the CITIES table below picks them).
  trips.txt       the trips of those routes, with direction_id.
  stop_times.txt  which child stops (platforms) those trips really call at. Only those stops
                  go into "stops": the realtime feed can only name stops a trip calls at.
  stops.txt       parent stations (id, name, lat/lon, MBTA municipality) and child stops.
  directions.txt  MBTA only: "direction" (West) and "direction_destination" (Boston College)
                  for each route and direction_id. These are the sign words.
  transfers.txt   minimum change times between two stops of the same station.

Station: one per GTFS parent station. id = the parent's stop_id. name = its stop_name as is:
neither agency adds " Station" to names except where it is the name (MBTA "North Station",
"South Station"), so nothing is stripped. boro = MBTA municipality; BART's feed has no city,
county or address, so it is "". aka = the parts of a name written with a slash
("JFK/UMass" -> "JFK", "UMass"; "12th St. / Oakland City Center" -> both parts), which is
the only alternative naming the feeds contain.

Platform: inside a station, routes that call at a common child stop share tracks and form
one platform record, so Park Street gets "pktrm.RL" and "pktrm.GL", while Ashmont keeps
Red and Mattapan apart. A platform's stop id is "<parent id without place->.<line codes>".
The realtime stop ids ("70075", "S20-1") are not platform ids; "stops" maps each of them to
the platform that holds it, and the app's adapter appends N or S itself.

Sides: GTFS direction_id 1 is side N, 0 is side S, in every city. (That is the MBTA's own
North/East/Inbound=1 pattern. BART's directions.txt calls 0 "North", so there N is the
south-ish side: the N sign is simply the words for direction_id 1.)

Signs (n, s) for each platform side:
  sign "directions" (Boston): the direction_destination of every route that runs that way
      at the platform. One destination: use it ("Alewife"). Several: the direction word
      + "bound" ("Westbound").
  sign "terminals" (BART): the last stop of every scheduled trip that runs that way past
      the platform. One terminal: its name. Two: "A / B". More: the direction word from
      directions.txt + "bound" ("Southbound").

changes: transfers.txt rows (transfer types 0, 1, 2 that carry min_transfer_time) between
two child stops of one station that sit on different platform records, largest time per
pair. Same-platform changes are left to the app's 180 s default.

Everything is sorted, so reruns give the same bytes.
"""
import csv
import io
import json
import os
import re
import sys
import urllib.request
import zipfile
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))

# ---------------------------------------------------------------------------------------
# PER-CITY TABLE. A third city is a new entry here.
#   zip          static GTFS zip
#   routes       GTFS route_id -> (label, line code, line name). label is what the app
#                draws in the circle (1-3 chars, no trailing X). Line code builds platform
#                ids; line name names a platform when a station has several.
#   order        labels in display order
#   boro         "municipality" = stops.txt municipality column, "" = leave empty
#   unscheduled_platforms  map child stops no trip calls at (see below) to a one-platform station
#   sign         "directions" or "terminals" (see module docstring)
#   terminal_short  optional, terminals only: whole-name replacements for signs
# ---------------------------------------------------------------------------------------
CITIES = {
    "boston": {
        "zip": "https://cdn.mbta.com/MBTA_GTFS.zip",
        # A line needs 5% of the busiest line's trips at a stop to count as running there. The
        # odd trips seen are under 1% (12 against 1,950); every regular line is far above 5%.
        "regular_share": 0.05,
        "routes": {
            "Red": ("RL", "RL", "Red Line"),
            "Mattapan": ("M", "ML", "Mattapan Line"),
            "Orange": ("OL", "OL", "Orange Line"),
            "Green-B": ("B", "GL", "Green Line"),
            "Green-C": ("C", "GL", "Green Line"),
            "Green-D": ("D", "GL", "Green Line"),
            "Green-E": ("E", "GL", "Green Line"),
            "Blue": ("BL", "BL", "Blue Line"),
        },
        "order": ["RL", "M", "OL", "B", "C", "D", "E", "BL"],
        "boro": "municipality",
        "sign": "directions",
        "unscheduled_platforms": True,
    },
    "bart": {
        "zip": "https://www.bart.gov/dev/schedules/google_transit.zip",
        # BART has one route_id per line and direction (Yellow-S = 1, Yellow-N = 2, ...).
        # 19/20 (Grey, Oakland Airport Connector, realtime_enabled=0) and BB-A/B (bus
        # bridges, route_type 3) are left out.
        "routes": {
            "1": ("Y", "Y", "Yellow"), "2": ("Y", "Y", "Yellow"),
            "3": ("O", "O", "Orange"), "4": ("O", "O", "Orange"),
            "5": ("G", "G", "Green"), "6": ("G", "G", "Green"),
            "7": ("R", "R", "Red"), "8": ("R", "R", "Red"),
            "11": ("B", "B", "Blue"), "12": ("B", "B", "Blue"),
        },
        "order": ["R", "O", "Y", "G", "B"],
        "boro": "",
        "sign": "terminals",
        # BART stops.txt has bus-bridge stops (M60-B ...) with no way to tell them apart
        "unscheduled_platforms": False,
        # terminal names as a sign: names written "A / B" keep the first part; these
        # replace a whole name (SFO is how BART's own route names write it)
        "terminal_short": {"San Francisco International Airport": "SFO"},
        # several terminals on a side: "" so the app names each train by its destination
        "multi": "blank",
        # BART legacy departures API (etd.aspx): the station abbreviation is the GTFS parent
        # stop_id; "color" names the line. stops_etd maps abbreviation -> platform id, or
        # abbreviation -> {label: platform id} where a station has several platform records.
        "etd_colors": {"YELLOW": "Y", "ORANGE": "O", "GREEN": "G", "RED": "R", "BLUE": "B"},
    },
    # ---- MTA commuter railroads. One platform per station (tracks are not known ahead of
    # time). direction_id 1 runs toward New York City in both feeds, 0 away from it.
    "lirr": {
        "zip": "https://rrgtfsfeeds.s3.amazonaws.com/gtfslirr.zip",
        # LIRR publishes no branch codes (stop_code is a 3-letter STATION code), so these
        # 2-letter labels are ours. Greenport Service shares the Ronkonkoma color and
        # tracks, and gets its own label because it is its own route_id.
        "routes": {
            "1": ("BA", "BA", "Babylon"), "2": ("HE", "HE", "Hempstead"),
            "3": ("OB", "OB", "Oyster Bay"), "4": ("RK", "RK", "Ronkonkoma"),
            "5": ("MK", "MK", "Montauk"), "6": ("LB", "LB", "Long Beach"),
            "7": ("FR", "FR", "Far Rockaway"), "8": ("WH", "WH", "West Hempstead"),
            "9": ("PW", "PW", "Port Washington"), "10": ("PJ", "PJ", "Port Jefferson"),
            "11": ("BP", "BP", "Belmont Park"), "12": ("CT", "CT", "City Terminal Zone"),
            "13": ("GP", "GP", "Greenport"),
        },
        "order": ["BA", "HE", "OB", "RK", "MK", "LB", "FR", "WH", "PW", "PJ", "BP", "CT", "GP"],
        "boro": "",
        "sign": "fixed", "fixed_n": "New York", "fixed_s": "Outbound",
        "one_platform": True,
        "unscheduled_platforms": False,
    },
    "mnr": {
        "zip": "https://rrgtfsfeeds.s3.amazonaws.com/gtfsmnr.zip",
        # Metro-North's own names are the line names (Hudson, Harlem, New Haven and its
        # New Canaan, Danbury and Waterbury branches); no short codes exist in the data.
        "routes": {
            "1": ("HU", "HU", "Hudson"), "2": ("HA", "HA", "Harlem"),
            "3": ("NH", "NH", "New Haven"), "4": ("NC", "NC", "New Canaan"),
            "5": ("DB", "DB", "Danbury"), "6": ("WB", "WB", "Waterbury"),
        },
        "order": ["HU", "HA", "NH", "NC", "DB", "WB"],
        "boro": "",
        "sign": "fixed", "fixed_n": "New York", "fixed_s": "Outbound",
        "one_platform": True,
        "unscheduled_platforms": False,
    },
    "msp": {
        "zip": "https://svc.metrotransit.org/mtgtfs/gtfs.zip",
        # Light rail only: 901 Blue, 902 Green. 906 (Airport Shuttle, route_type 0) and
        # the 903-905/921-925 bus rapid transit lines are left out.
        "routes": {"901": ("B", "BL", "Blue"), "902": ("G", "GL", "Green")},
        "order": ["B", "G"],
        "boro": "",
        # No parent stations for most platforms: one station per station name (with
        # "Platform N" removed), joined through parent_station where the feed has one.
        "station_key": "name",
        "one_platform": True,
        "unscheduled_platforms": False,
        "sign": "headsign", "multi": "blank",
    },
    # ---- Boards from the agency's own JSON (no usable GTFS-realtime). "kind" picks the builder.
    "path": {
        "kind": "path",
        "zip": "https://data.trilliumtransit.com/gtfs/path-nj-us/path-nj-us.zip",
        # JSON station code (consideredStation) -> GTFS parent station name. The GTFS has no
        # codes, so this 13-line table is the join.
        "codes": {
            "NWK": "Newark", "HAR": "Harrison", "JSQ": "Journal Square", "GRV": "Grove Street",
            "NEW": "Newport", "EXP": "Exchange Place", "HOB": "Hoboken",
            "WTC": "World Trade Center", "CHR": "Christopher Street", "09S": "9th Street",
            "14S": "14th Street", "23S": "23rd Street", "33S": "33rd Street",
        },
        # GTFS route_id -> (label, name). PATH names lines by their ends and a color.
        "routes": {
            "862": ("NW", "Newark - World Trade Center"),
            "860": ("HW", "Hoboken - World Trade Center"),
            "859": ("H3", "Hoboken - 33rd Street"),
            "861": ("J3", "Journal Square - 33rd Street"),
            "1024": ("JH", "Journal Square - 33rd Street (via Hoboken)"),
            "74320": ("NHS", "Newark - Harrison Shuttle"),
            "77285": ("W3", "World Trade Center - 33rd Street"),
        },
        "order": ["NW", "HW", "H3", "J3", "JH", "NHS", "W3"],
        # JSON lineColor -> label (a two-color value is the combined line). 65C100 is
        # shared by Hoboken-WTC (HW) and WTC-33rd (W3): the message's target tells them apart.
        "colors": {"D93A30": "NW", "65C100": "HW", "65C100|33S": "W3", "4D92FB": "H3",
                   "FF9900": "J3", "4D92FB,FF9900": "JH", "8C3C96": "NHS"},
        # sign words per station: (N = ToNY, S = ToNJ). "" where trains on that side go
        # to several places or there are none.
        "signs": {
            "NWK": ("New York", ""), "HAR": ("World Trade Center", "Newark"),
            "JSQ": ("New York", "Newark"), "GRV": ("New York", "New Jersey"),
            "NEW": ("New York", "New Jersey"), "EXP": ("World Trade Center", "New Jersey"),
            "HOB": ("New York", "Journal Square"), "WTC": ("", "New Jersey"),
            "CHR": ("33rd Street", "New Jersey"), "09S": ("33rd Street", "New Jersey"),
            "14S": ("33rd Street", "New Jersey"), "23S": ("33rd Street", "New Jersey"),
            "33S": ("", "New Jersey"),
        },
    },
    "phl": {
        "kind": "phl",
        "zip": "https://www3.septa.org/developer/gtfs_public.zip",  # holds google_rail.zip
        "inputs_page": "https://www3.septa.org/VIRegionalRail.html",
        # SEPTA's own three-letter route_ids are the labels.
        "line_names": {
            "Airport": "AIR", "Chestnut Hill East": "CHE", "Chestnut Hill West": "CHW",
            "Cynwyd": "CYN", "Fox Chase": "FOX", "Lansdale/Doylestown": "LAN",
            "Media/Wawa": "MED", "Manayunk/Norristown": "NOR", "Paoli/Thorndale": "PAO",
            "Trenton": "TRE", "Warminster": "WAR", "Wilmington/Newark": "WIL",
            "West Trenton": "WTR",
        },
        "order": ["AIR", "CHE", "CHW", "CYN", "FOX", "LAN", "MED", "NOR", "PAO", "TRE", "WAR", "WIL", "WTR"],
        # static stop_name -> (name shown, exact name the Arrivals API takes). Names that
        # are the same in both need no entry. The API names are the "Parameter" column of
        # SEPTA's Regional Rail Inputs page; "Wawa" is not on that page and was tried as is.
        "api": {
            "Gray 30th St Station": ("30th Street Station", "30th Street Station"),
            "9th St Lansdale": ("9th Street", "9th St"),
            "Richard Allen Ln": ("Allen Lane", "Allen Lane"),
            "Churchman's Crossing": ("Churchmans Crossing", "Churchmans Crossing"),
            "Chelten Av": ("Chelten Avenue", "Chelten Avenue"),
            "Chester Transit Center": ("Chester Transportation Center", "Chester TC"),
            "Claymont Transit Center": ("Claymont", "Claymont"),
            "Delaware Valley University": ("Delaware Valley University", "Delaware Valley College"),
            "Jefferson Station": ("Jefferson Station", "Market East"),
            "Eastwick": ("Eastwick", "Eastwick Station"),
            "Fern Rock Transit Center": ("Fern Rock Transportation Center", "Fern Rock TC"),
            "Highland Av": ("Highland Avenue", "Highland Ave"),
            "Newark DE": ("Newark", "Newark"),
            "North Philadelphia Amtrak": ("North Philadelphia", "North Philadelphia"),
            "North Philadelphia Septa": ("North Philadelphia", "North Philadelphia"),
            "Norristown Elm Street": ("Elm Street, Norristown", "Elm St"),
            "Norristown Transit Center": ("Norristown Transportation Center", "Norristown TC"),
            "Queen Ln": ("Queen Lane", "Queen Lane"),
            "Washington Ln": ("Washington Lane", "Washington Lane"),
            "Wynnefield Av": ("Wynnefield Avenue", "Wynnefield Avenue"),
            "Penn Medicine Station": ("Penn Medicine Station", "Penn Medicine Station"),
            "Airport Terminals C & D": ("Airport Terminals C & D", "Airport Terminal C-D"),
            "Airport Terminals E & F": ("Airport Terminals E & F", "Airport Terminal E-F"),
            "Elwyn": ("Elwyn", "Elwyn Station"),
            "Fernwood-Yeadon": ("Fernwood-Yeadon", "Fernwood"),
            "Fort Washington": ("Fort Washington", "Ft Washington"),
            "Holmesburg Junction": ("Holmesburg Junction", "Holmesburg Jct"),
            "Mount Airy": ("Mount Airy", "Mt Airy"),
            "North Broad": ("North Broad", "North Broad St"),
            "Temple University": ("Temple University", "Temple U"),
            "Trenton Transit Center": ("Trenton Transit Center", "Trenton"),
            "Wayne Junction": ("Wayne Junction", "Wayne Jct"),
        },
        # stations of Center City: no sign there (trains go on to other Center City stops)
        "center": ["Gray 30th St Station", "Suburban Station", "Jefferson Station"],
        # which static direction_id is toward Center City, per line (Pennsylvania RR side
        # lines 0, Reading side lines 1). The Arrivals API's Northbound is direction_id 0.
        "inbound_dir": {"AIR": 0, "CHW": 0, "CYN": 0, "MED": 0, "PAO": 0, "TRE": 0, "WIL": 0,
                        "CHE": 1, "FOX": 1, "LAN": 1, "NOR": 1, "WAR": 1, "WTR": 1},
    },
}


def fetch(city, cfg):
    d = os.path.join(HERE, "gtfs", city)
    if not os.path.exists(os.path.join(d, "stop_times.txt")):
        os.makedirs(d, exist_ok=True)
        req = urllib.request.Request(cfg["zip"], headers={"User-Agent": "Mozilla/5.0 (compatible; gtfs-build)"})
        with urllib.request.urlopen(req, timeout=120) as r:
            data = r.read()
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            z.extractall(d)
    return d


def rows(d, name):
    path = os.path.join(d, name)
    if not os.path.exists(path):
        return
    with open(path, newline="", encoding="utf-8-sig") as f:
        yield from csv.DictReader(f)


def station_name(raw):
    return re.sub(r"\s+Platform\s*\d*$", "", raw).strip()


def slug(name):
    return re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")


def short_id(parent_id):
    return parent_id[len("place-"):] if parent_id.startswith("place-") else parent_id.lower()


def aka_for(name):
    if "/" not in name:
        return []
    parts = [p.strip() for p in name.split("/")]
    return [p for p in parts if len(p) >= 3 and p != name]


def trip_stop_index(d, trips):
    """trip_id -> ordered list of stop_ids, for the given trips only."""
    seqs = defaultdict(list)
    for r in rows(d, "stop_times.txt"):
        if r["trip_id"] in trips:
            seqs[r["trip_id"]].append((int(r["stop_sequence"]), r["stop_id"]))
    return {t: [s for _, s in sorted(v)] for t, v in seqs.items()}


def build_path(city, cfg, d):
    """PATH: 13 stations, one platform each; stops = JSON station code -> platform id."""
    stops = {s["stop_id"]: s for s in rows(d, "stops.txt")}
    parents = {s["stop_name"]: s for s in stops.values() if s["location_type"] == "1"}
    cities = defaultdict(Counter)
    for r in rows(d, "stop_attributes.txt"):
        c = stops.get(r["stop_id"])
        if c and c["parent_station"]:
            cities[c["parent_station"]][r["stop_city"]] += 1
    trips = {t["trip_id"]: t["route_id"] for t in rows(d, "trips.txt") if t["route_id"] in cfg["routes"]}
    seen = defaultdict(set)
    for tid, seq in trip_stop_index(d, trips).items():
        for sid in seq:
            p = stops[sid]["parent_station"] or sid
            seen[p].add(cfg["routes"][trips[tid]][0])
    rank = {l: i for i, l in enumerate(cfg["order"])}
    stations, stop_map = [], {}
    for code, name in sorted(cfg["codes"].items(), key=lambda kv: kv[1].lower()):
        p = parents[name]
        labels = sorted(seen[p["stop_id"]], key=lambda l: rank[l])
        plat = code.lower()
        n, s_ = cfg["signs"][code]
        stations.append({
            "id": p["stop_id"], "name": name,
            "boro": cities[p["stop_id"]].most_common(1)[0][0] if cities[p["stop_id"]] else "",
            "lat": round(float(p["stop_lat"]), 5), "lon": round(float(p["stop_lon"]), 5),
            "routes": labels,
            "platforms": [{"stop": plat, "name": name, "routes": labels, "n": n, "s": s_}],
        })
        stop_map[code] = plat
    return {"city": city, "stations": stations, "stops": dict(sorted(stop_map.items())),
            "routes": {r: v[0] for r, v in sorted(cfg["routes"].items())},
            "colors": dict(sorted(cfg["colors"].items()))}


def build_phl(city, cfg, d):
    """SEPTA Regional Rail: one platform per station; stops = exact Arrivals API station name."""
    stops = {s["stop_id"]: s for s in rows(d, "stops.txt")}
    trips = {t["trip_id"]: (t["route_id"], int(t["direction_id"])) for t in rows(d, "trips.txt")}
    seqs = trip_stop_index(d, trips)
    groups = defaultdict(list)  # display name -> static stop ids
    api_of = {}
    for sid, row in stops.items():
        disp, api = cfg["api"].get(row["stop_name"], (row["stop_name"], row["stop_name"]))
        groups[disp].append(sid)
        api_of[disp] = api
    sid_group = {sid: disp for disp, ids in groups.items() for sid in ids}
    center = {stops[i]["stop_name"] for i in stops if stops[i]["stop_name"] in cfg["center"]}
    center_ids = {i for i in stops if stops[i]["stop_name"] in center}
    side_in = defaultdict(set)    # (group, side) -> {inbound?}
    side_end = defaultdict(set)   # (group, side) -> final names
    routes_at = defaultdict(set)
    for tid, seq in seqs.items():
        route, dd = trips[tid]
        inbound = dd == cfg["inbound_dir"][route]
        end = sid_group[seq[-1]]
        for i, sid in enumerate(seq):
            g = sid_group[sid]
            routes_at[g].add(route)
            if i < len(seq) - 1:
                side = "N" if dd == 0 else "S"
                side_in[(g, side)].add(inbound)
                side_end[(g, side)].add(end)
    rank = {l: i for i, l in enumerate(cfg["order"])}
    table = []
    p = os.path.join(HERE, "feeds", "phl-inputs-table.json")
    if os.path.exists(p):
        table = {b for _, b in json.load(open(p, encoding="utf-8"))}
    stations, stop_map, unlisted = [], {}, []
    for disp in sorted(groups, key=str.lower):
        ids = sorted(groups[disp])
        api = api_of[disp]
        if table and api not in table:
            unlisted.append(api)
        labels = sorted(routes_at[disp], key=lambda l: rank[l])
        signs = {}
        for side in ("N", "S"):
            ins, ends = side_in.get((disp, side), set()), side_end.get((disp, side), set())
            if any(stops[i]["stop_name"] in center for i in ids) or not ins:
                signs[side] = ""
            elif ins == {True}:
                signs[side] = "Center City"
            elif ins == {False} and len(ends) == 1:
                signs[side] = next(iter(ends))
            else:
                signs[side] = ""
        names = {stops[i]["stop_name"] for i in ids} | {api}
        aka = sorted(n for n in names if n != disp)
        plat = slug(api)
        rec = {"id": ids[0], "name": disp, "boro": "",
               "lat": round(sum(float(stops[i]["stop_lat"]) for i in ids) / len(ids), 5),
               "lon": round(sum(float(stops[i]["stop_lon"]) for i in ids) / len(ids), 5),
               "routes": labels,
               "platforms": [{"stop": plat, "name": disp, "routes": labels, "n": signs["N"], "s": signs["S"]}]}
        if aka:
            rec["aka"] = aka
        stations.append(rec)
        stop_map[api] = plat
    print("API names not on SEPTA's Regional Rail Inputs page (tried as is): %s" % ", ".join(unlisted))
    return {"city": city, "stations": stations, "stops": dict(sorted(stop_map.items())),
            "routes": {r: r for r in sorted({r for v in routes_at.values() for r in v})},
            "lines": dict(sorted(cfg["line_names"].items()))}


def build(city):
    cfg = CITIES[city]
    d = fetch(city, cfg)
    if cfg.get("kind") == "path":
        return build_path(city, cfg, d)
    if cfg.get("kind") == "phl":
        return build_phl(city, cfg, d)
    R = cfg["routes"]
    label_rank = {l: i for i, l in enumerate(cfg["order"])}

    trips = {}
    headsign = {}
    for t in rows(d, "trips.txt"):
        if t["route_id"] in R:
            trips[t["trip_id"]] = (t["route_id"], int(t["direction_id"] or 0))
            headsign[t["trip_id"]] = t.get("trip_headsign", "")

    stops = {s["stop_id"]: s for s in rows(d, "stops.txt")}
    for s_ in stops.values():
        for col in ("parent_station", "location_type", "stop_code", "municipality"):
            s_.setdefault(col, "")

    by_name = cfg.get("station_key") == "name"

    def parent_of(sid):
        s = stops[sid]
        if s["parent_station"]:
            return s["parent_station"]
        return "name:" + slug(station_name(s["stop_name"])) if by_name else sid

    def info(pid, kids):
        """Name, coordinates and extra columns of a station (a parent, or a name group)."""
        if pid in stops:
            return stops[pid]
        rows_ = [stops[k] for k in kids]
        return {"stop_name": station_name(rows_[0]["stop_name"]),
                "stop_lat": sum(float(r["stop_lat"]) for r in rows_) / len(rows_),
                "stop_lon": sum(float(r["stop_lon"]) for r in rows_) / len(rows_),
                "stop_code": "", "municipality": ""}

    # child stop -> routes and (route, dir) calling there; terminals per (child, dir)
    child_routes = defaultdict(set)
    child_rd = defaultdict(set)
    child_trips = defaultdict(Counter)  # child stop -> trips of each route that call there
    last = {}  # trip -> (seq, stop)
    seen_stops = {}
    by_trip = {}
    for st in rows(d, "stop_times.txt"):
        t = trips.get(st["trip_id"])
        if not t:
            continue
        sid = st["stop_id"]
        child_routes[sid].add(t[0])
        child_rd[sid].add(t)
        child_trips[sid][t[0]] += 1
        seq = int(st["stop_sequence"])
        cur = last.get(st["trip_id"])
        if cur is None or seq > cur[0]:
            last[st["trip_id"]] = (seq, sid)
        by_trip.setdefault(st["trip_id"], set()).add(sid)

    # A route is one of a stop's lines only if it runs there in regular service. A few odd
    # trips are not a line: the MBTA schedules 12 Green Line B and C trips a day through
    # Science Park/West End, where the D and E run 1,950, and B and C do not stop there.
    # Where the city's entry says so ("regular_share"), a route with fewer trips than that
    # share of the busiest route's, at the same stop, is left out of the stop's lines (the
    # stop still maps, so a realtime trip is still read). It is for a city whose routes are
    # all alike in size: LIRR's City Terminal Zone is one route that every branch passes
    # through, and would put the rest under any share.
    share = cfg.get("regular_share")
    for sid, counts in child_trips.items():
        if share:
            top = max(counts.values())
            child_routes[sid] = {r for r, n in counts.items() if n >= share * top}

    # terminal parent name per trip
    term = {tid: stops[parent_of(sid)]["stop_name"] if parent_of(sid) in stops
            else station_name(stops[sid]["stop_name"]) for tid, (_, sid) in last.items()}

    directions = {}
    for r in rows(d, "directions.txt"):
        directions[(r["route_id"], int(r["direction_id"]))] = (r["direction"], r.get("direction_destination", ""))

    # children per parent
    by_parent = defaultdict(list)
    for sid in child_routes:
        by_parent[parent_of(sid)].append(sid)

    stations = []
    extras = []
    stop_map = {}
    child_platform = {}
    for pid, kids in by_parent.items():
        p = info(pid, kids)
        # union lines (by line code) that share a child stop
        parent_uf = {}
        child_codes = {}

        def find(x):
            while parent_uf.setdefault(x, x) != x:
                parent_uf[x] = parent_uf[parent_uf[x]]
                x = parent_uf[x]
            return x

        one = cfg.get("one_platform")
        for k in kids:
            codes = sorted({R[r][1] for r in child_routes[k]})
            if one:
                codes = ["*"]
                child_codes[k] = codes
            for c in codes[1:]:
                parent_uf[find(c)] = find(codes[0])
            find(codes[0])
        comps = defaultdict(set)
        for k in kids:
            for r in child_routes[k]:
                comps[find("*" if one else R[r][1])].add(k)
        plats = []
        for root, ks in comps.items():
            routes_here = sorted({r for k in ks for r in child_routes[k]})
            labels = sorted({R[r][0] for r in routes_here}, key=lambda l: label_rank[l])
            codes = []
            for r in sorted(routes_here, key=lambda r: label_rank[R[r][0]]):
                if R[r][1] not in codes:
                    codes.append(R[r][1])
            plats.append((labels, codes, routes_here, sorted(ks)))
        plats.sort(key=lambda x: (label_rank[x[0][0]], x[1]))
        name = p["stop_name"]
        records = []
        for labels, codes, routes_here, ks in plats:
            if one:
                pstop = (p.get("stop_code") or "").lower() or slug(p["stop_name"]) if pid in stops \
                    else pid[len("name:"):]
                pstop = re.sub(r"[^A-Za-z0-9._-]", "", pstop) or short_id(pid)
            else:
                pstop = short_id(pid) + "." + "".join(codes)
            if not one and pstop[-1] in "NS":
                pstop += "0"
            line_names = []
            for r in routes_here:
                if R[r][2] not in line_names:
                    line_names.append(R[r][2])
            signs = {}
            for side, dirid in (("n", 1), ("s", 0)):
                signs[side] = sign_for(cfg, directions, routes_here, dirid, ks, child_rd, by_trip, trips, term, name, headsign)
            records.append({
                "stop": pstop,
                # What a rider calls the stop: the station's name, not the station and its lines.
                "name": name,
                "routes": labels,
                "n": signs["n"],
                "s": signs["s"],
            })
            for k in ks:
                stop_map[k] = pstop
                child_platform[k] = pstop
        # Platforms of this station that no scheduled trip calls at but the realtime feed can
        # still name (MBTA "Oak Grove-01": the first stop of an unscheduled Orange Line trip).
        # Only where the station has one platform record, so the choice is not a guess.
        if len(records) == 1 and cfg["unscheduled_platforms"]:
            for sid, row in stops.items():
                if (row["parent_station"] == pid and row.get("location_type", "0") in ("", "0")
                        and sid not in stop_map and row.get("vehicle_type", "1") in ("", "0", "1")):
                    stop_map[sid] = records[0]["stop"]
                    extras.append(sid)
        st_labels = sorted({l for rec in records for l in rec["routes"]}, key=lambda l: label_rank[l])
        station = {
            "id": pid[len("name:"):] if pid.startswith("name:") else pid,
            "name": name,
            "boro": p.get("municipality", "") if cfg["boro"] == "municipality" else "",
            "lat": round(float(p["stop_lat"]), 5),
            "lon": round(float(p["stop_lon"]), 5),
            "routes": st_labels,
            "platforms": records,
        }
        aka = aka_for(name)
        if aka:
            station["aka"] = aka
        stations.append(station)

    # changes
    best = defaultdict(int)
    parent_of_platform = {}
    for st in stations:
        for pl in st["platforms"]:
            parent_of_platform[pl["stop"]] = st["id"]
    for t in rows(d, "transfers.txt"):
        a, b = t["from_stop_id"], t["to_stop_id"]
        if a not in child_platform or b not in child_platform:
            continue
        if t.get("transfer_type", "") not in ("0", "1", "2") or not t.get("min_transfer_time", "").strip():
            continue
        pa, pb = child_platform[a], child_platform[b]
        if pa == pb or parent_of_platform[pa] != parent_of_platform[pb]:
            continue
        best[(pa, pb)] = max(best[(pa, pb)], int(float(t["min_transfer_time"])))
    by_station = defaultdict(list)
    for (pa, pb), sec in sorted(best.items()):
        by_station[parent_of_platform[pa]].append({"from": pa, "to": pb, "seconds": sec})
    for st in stations:
        if st["id"] in by_station:
            st["changes"] = by_station[st["id"]]

    stations.sort(key=lambda s: (s["name"].lower(), s["id"]))
    out = {
        "city": city,
        "stations": stations,
        "stops": dict(sorted(stop_map.items())),
        "routes": dict(sorted((r, R[r][0]) for r in R)),
    }
    if cfg.get("etd_colors"):
        etd = {}
        for st in stations:
            if len(st["platforms"]) == 1:
                etd[st["id"]] = st["platforms"][0]["stop"]
            else:
                etd[st["id"]] = {l: pl["stop"] for pl in st["platforms"] for l in pl["routes"]}
        out["stops_etd"] = dict(sorted(etd.items()))
        out["colors_etd"] = dict(sorted(cfg["etd_colors"].items()))
    out["_extras"] = sorted(extras)
    # sides on which no scheduled train can be boarded (every trip of that direction that
    # calls here ends here)
    dead = []
    last_stop = {tid: sid for tid, (_, sid) in last.items()}
    for st in stations:
        for pl in st["platforms"]:
            kset = {k for k, v in child_platform.items() if v == pl["stop"]}
            for side, dirid in (("N", 1), ("S", 0)):
                calls = [tid for tid, (r, dd) in trips.items() if dd == dirid and by_trip.get(tid, set()) & kset]
                if calls and all(last_stop[tid] in kset for tid in calls):
                    dead.append("%s %s" % (pl["stop"], side))
                if not calls:
                    dead.append("%s %s (no trips)" % (pl["stop"], side))
    out["_dead"] = dead
    return out


def sign_for(cfg, directions, routes_here, dirid, ks, child_rd, by_trip, trips, term, here, headsign):
    word_counts = Counter()
    dests = set()
    for r in routes_here:
        if (r, dirid) in directions:
            w, dest = directions[(r, dirid)]
            word_counts[w] += 1
            if cfg["sign"] == "directions" and dest:
                dests.add(dest)
    word = word_counts.most_common(1)[0][0] if word_counts else ""
    word = word if word.lower().endswith("bound") or not word else word + "bound"
    if cfg["sign"] == "terminals":
        dests = set()
        kset = set(ks)
        for tid, (route, dd) in trips.items():
            if dd == dirid and route in routes_here and term.get(tid, here) != here and by_trip.get(tid, set()) & kset:
                nm = term[tid]
                nm = cfg.get("terminal_short", {}).get(nm, nm.split(" / ")[0])
                dests.add(nm)
        # a trip that ends at this very station is not a train a rider boards: skipped above
    if cfg["sign"] == "fixed":
        return cfg["fixed_n"] if dirid == 1 else cfg["fixed_s"]
    if cfg["sign"] == "headsign":
        dests = set()
        kset = set(ks)
        for tid, (route, dd) in trips.items():
            if dd == dirid and route in routes_here and term.get(tid, here) != here and by_trip.get(tid, set()) & kset:
                dests.add(headsign[tid])
    if len(dests) == 1:
        return next(iter(dests))
    if cfg.get("multi") == "blank":
        return ""
    if cfg["sign"] == "terminals" and len(dests) == 2:
        return " / ".join(sorted(dests))
    return word


def main():
    if len(sys.argv) != 2 or sys.argv[1] not in CITIES:
        sys.exit("usage: build_city.py <%s>" % "|".join(CITIES))
    city = sys.argv[1]
    out = build(city)
    path = os.path.join(HERE, "..", "src", "main", "assets", "stations-%s.json" % city)
    extras = out.pop("_extras", [])
    dead = out.pop("_dead", [])
    with open(path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, separators=(",", ":"))
        f.write("\n")
    if dead:
        print("sides with no boardable scheduled train (every trip that calls there ends there): %s" % ", ".join(dead))
    plats = sum(len(s["platforms"]) for s in out["stations"])
    changes = sum(len(s.get("changes", [])) for s in out["stations"])
    if extras:
        print("%d of the mapped stops are platforms no scheduled trip calls at: %s" % (len(extras), " ".join(extras)))
    print("%s: %d stations, %d platforms, %d stops mapped, %d routes (%s), %d changes -> %s" % (
        city, len(out["stations"]), plats, len(out["stops"]), len(out["routes"]),
        " ".join("%s=%s" % kv for kv in out["routes"].items()), changes, path))


if __name__ == "__main__":
    main()
