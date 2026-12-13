"""Track geometry and the published platform evidence used by fix_stops."""

import csv
import gzip
import re
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path

INPUT = Path(__file__).resolve().parents[1] / "matsim_input"
DOCTYPE = {
    "network": '<!DOCTYPE network SYSTEM "http://www.matsim.org/files/dtd/network_v2.dtd">',
    "transitSchedule": '<!DOCTYPE transitSchedule SYSTEM "http://www.matsim.org/files/dtd/transitSchedule_v2.dtd">',
}


def read_xml(path):
    with (gzip.open if str(path).endswith(".gz") else open)(path, "rb") as f:
        return ET.parse(f)


def write_xml(tree, path):
    opener = gzip.open if str(path).endswith(".gz") else open
    with opener(path, "wb") as f:
        f.write(b'<?xml version="1.0" encoding="UTF-8"?>\n')
        f.write((DOCTYPE[tree.getroot().tag] + "\n").encode())
        tree.write(f, encoding="utf-8")


def rows(path):
    with open(path, encoding="utf-8", newline="") as f:
        yield from csv.DictReader(f)


def codes(value):
    return {p.strip().lstrip("0") for p in re.split("[;/|]", value)} - {""}


def platforms(tables):
    """Accept a directly matched way or another way with the same track number."""
    ways = defaultdict(set)
    for row in rows(tables / "A01/ways.csv"):
        for code in codes(row["track_ref"]):
            ways[code].add(row["way_id"])
    result = {}
    for r in rows(tables / "A03a/platform_tracks.csv"):
        if r["method"] in ("track_ref", "stop_node") and r["way_ids"]:
            result[r["stop_id"]] = set(r["way_ids"].split(";")).union(
                *(ways[c] for c in codes(r["platform_code"]))
            )
    return result


def link_info(el):
    return dict(frm=el.get("from"), to=el.get("to"), length=float(el.get("length")),
                way=el.findtext("attributes/attribute[@name='osm:way:id']"),
                boundary=el.get("boundaryExtension") == "true" or el.get("id").startswith("ext_"))


class Net:
    def __init__(self, links):
        self.links = links
        self.out = defaultdict(list)
        for lid, link in links.items():
            self.out[link["frm"]].append(lid)

    def opposite(self, lid):
        link = self.links[lid]
        return next((e for e in self.out[link["to"]] if self.links[e]["to"] == link["frm"]), None)


def platform_net(path, eligible):
    """The routed network drops unused track. Keep the real platform links and nodes for turnbacks."""
    nodes, links, data = {}, {}, {}
    with gzip.open(path) as f:
        for _, el in ET.iterparse(f):
            key = el.get("id")
            if el.tag == "node":
                nodes[key] = el
            elif el.tag == "link":
                if "rail" in el.get("modes", "").split(","):
                    info = link_info(el)
                    if info["way"] in eligible:
                        data[key], links[key] = info, el
                        continue
                el.clear()
    used = {v[end] for v in data.values() for end in ("frm", "to")}
    return Net(data), links, {key: nodes[key] for key in used}
