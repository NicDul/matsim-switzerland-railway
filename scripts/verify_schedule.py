#!/usr/bin/env python3
"""Require the same trains, platforms and timetable before and after routing."""
import argparse
from pathlib import Path

from timetable import read_schedule, verify


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    default = Path(__file__).resolve().parents[1] / "matsim_input/tmp/schedule_gtfs_filtered.xml.gz"
    parser.add_argument("schedule", type=Path)
    parser.add_argument("reference", type=Path, nargs="?", default=default)
    args = parser.parse_args()
    trips = read_schedule(args.schedule)
    verify(trips, args.reference)
    print(f"SIGNATURE IDENTICAL ({len(trips)} departures, {sum(len(t.stops) for t in trips.values())} calls)")


if __name__ == "__main__":
    main()
