#!/usr/bin/env python3
"""Writes the board rows the tool's JSON readers are tested against.

    python3 tool/scripts/boards_expected.py

For three stations of each of PATH, SEPTA Regional Rail and BART it runs the reference
reader in boards_json.py over the saved responses and writes every row it gives, as
(platform id, side, line label, destination, arrival in unix seconds, train id), to
tool/src/test/resources/cities/boards-expected.json. The Kotlin readers must give the same rows.
"""
import json
import os

import boards_json as ref

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "src", "test", "resources", "cities", "boards-expected.json")

READERS = {"path": ref.board_path, "phl": ref.board_phl, "bart": ref.board_bart}


def main():
    out = {}
    for system, names in ref.SAMPLES.items():
        out[system] = {}
        for name in names:
            station, rows, now = READERS[system](name)
            platforms = {p["stop"] for p in station["platforms"]}
            out[system][name] = {
                "now": now,
                "rows": sorted([list(r) for r in rows if r[0] in platforms], key=lambda r: (r[0], r[1], r[4], r[2], r[3], r[5])),
            }
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(out, f, indent=1, sort_keys=True)
        f.write("\n")
    print("rows:", {s: {n: len(v["rows"]) for n, v in d.items()} for s, d in out.items()})


if __name__ == "__main__":
    main()
