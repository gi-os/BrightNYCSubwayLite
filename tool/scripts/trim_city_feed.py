#!/usr/bin/env python3
"""Cuts a city's real GTFS-realtime feeds down to test fixtures.

    python3 tool/scripts/trim_city_feed.py boston TripUpdates.pb Alerts.pb

Boston's whole-system feeds are 575 KB of trip updates and 227 KB of alerts, and most of
them are buses, commuter rail and ferries. The fixtures in
tool/src/test/resources/cities/<city>/ keep the feed header and, byte for byte, every
entity that is about the city's rail (a trip whose route is in the station file's "routes"
table; an alert that names such a route or a stop in its "stops" table) plus some that are
not, evenly spread through the feed, so the tests can show they are left out.

Nothing is re-encoded: each kept entity is the exact bytes the agency sent.
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "src", "main", "assets")
OUT = os.path.join(HERE, "..", "src", "test", "resources", "cities")

OTHER_TRIPS = 40
OTHER_ALERTS = 30


def varint(b, p):
    shift = 0
    result = 0
    while True:
        c = b[p]
        p += 1
        result |= (c & 0x7F) << shift
        if not c & 0x80:
            return result, p
        shift += 7


def fields(b, p=0, end=None):
    """Yields (field, wire, value, start, end) for each field of a message."""
    end = len(b) if end is None else end
    while p < end:
        start = p
        tag, p = varint(b, p)
        field, wire = tag >> 3, tag & 7
        if wire == 0:
            value, p = varint(b, p)
        elif wire == 1:
            value, p = b[p:p + 8], p + 8
        elif wire == 5:
            value, p = b[p:p + 4], p + 4
        elif wire == 2:
            n, p = varint(b, p)
            value, p = b[p:p + n], p + n
        else:
            raise ValueError("wire type %d" % wire)
        yield field, wire, value, start, p


def split(data):
    """The raw header and the raw entities (with their bodies) of a feed."""
    header, entities = b"", []
    for f, w, v, start, end in fields(data):
        if f == 1 and w == 2:
            header = data[start:end]
        elif f == 2 and w == 2:
            entities.append((data[start:end], v))
    return header, entities


def trip_route(entity):
    for f, w, v, _, _ in fields(entity):
        if f == 3 and w == 2:
            for f2, w2, v2, _, _ in fields(v):
                if f2 == 1 and w2 == 2:
                    for f3, w3, v3, _, _ in fields(v2):
                        if f3 == 5 and w3 == 2:
                            return v3.decode()
    return ""


def canceled(entity):
    """True for a trip update whose trip is marked CANCELED (schedule_relationship 3)."""
    for f, w, v, _, _ in fields(entity):
        if f == 3 and w == 2:
            for f2, w2, v2, _, _ in fields(v):
                if f2 == 1 and w2 == 2:
                    for f3, w3, v3, _, _ in fields(v2):
                        if f3 == 4 and w3 == 0 and v3 == 3:
                            return True
    return False


def alert_names(entity):
    """Every route id and stop id an alert names."""
    names = set()
    for f, w, v, _, _ in fields(entity):
        if f == 5 and w == 2:
            for f2, w2, v2, _, _ in fields(v):
                if f2 == 5 and w2 == 2:
                    for f3, w3, v3, _, _ in fields(v2):
                        if f3 in (2, 5) and w3 == 2:
                            names.add(v3.decode())
    return names


def spread(items, n):
    """About n of items, evenly spread through them."""
    if len(items) <= n:
        return list(items)
    step = len(items) / n
    return [items[int(i * step)] for i in range(n)]


def write(path, header, kept):
    with open(path, "wb") as f:
        f.write(header)
        for raw in kept:
            f.write(raw)
    return len(header) + sum(len(r) for r in kept)


def main():
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    city, trips_path, alerts_path = sys.argv[1:]
    with open(os.path.join(ASSETS, "stations-%s.json" % city), encoding="utf-8") as f:
        table = json.load(f)
    routes, stops = table["routes"], table["stops"]
    out = os.path.join(OUT, city)
    os.makedirs(out, exist_ok=True)

    header, entities = split(open(trips_path, "rb").read())
    rail = [raw for raw, body in entities if trip_route(body) in routes]
    rest = [raw for raw, body in entities if trip_route(body) not in routes]
    # A canceled trip that is not rail is kept first: the tests show that it is left out.
    called_off = [raw for raw, body in entities if trip_route(body) not in routes and canceled(body)]
    others = called_off + spread([r for r in rest if r not in called_off], OTHER_TRIPS - len(called_off))
    kept = rail + others
    size = write(os.path.join(out, "tripupdates.pb"), header, kept)
    print("trip updates: kept %d rail and %d others of %d entities, %d bytes" % (len(rail), len(kept) - len(rail), len(entities), size))

    header, entities = split(open(alerts_path, "rb").read())

    def about_rail(body):
        return any(n in routes or n in stops for n in alert_names(body))

    rail = [raw for raw, body in entities if about_rail(body)]
    rest = [raw for raw, body in entities if not about_rail(body)]
    kept = rail + spread(rest, OTHER_ALERTS)
    size = write(os.path.join(out, "alerts.pb"), header, kept)
    print("alerts: kept %d rail and %d others of %d entities, %d bytes" % (len(rail), len(kept) - len(rail), len(entities), size))


if __name__ == "__main__":
    main()
