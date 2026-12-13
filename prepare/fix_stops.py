#!/usr/bin/env python3
"""Put the whole train on its platform. Preserve stop order, platform and timetable."""

import argparse
import csv
import json
import xml.etree.ElementTree as ET
from pathlib import Path

if __package__:
    from . import stoplib as G, vehicles as fleet
else:
    import stoplib as G
    import vehicles as fleet


def extension(net, head, needed, degree, ways):
    """Follow an unambiguous platform track with a real return path, stopping before a switch."""
    path = []
    while needed > 0:
        node = net.links[head]["to"]
        choices = [e for e in net.out[node] if e != net.opposite(head)]
        if degree.get(node, 2) >= 3 or len(choices) != 1:
            return []
        head = choices[0]
        link = net.links[head]
        reverse = net.opposite(head)
        if (head in path or not reverse or link["way"] not in ways
                or net.links[reverse]["way"] != link["way"] or degree.get(link["to"], 2) >= 3):
            return []
        needed -= link["length"]
        path.append(head)
    return path


def standing_room(net, links, k, degree):
    distance = 0
    for i in range(k, -1, -1):
        link = net.links[links[i]]
        if link["boundary"]:
            break
        distance += link["length"]
        if degree.get(link["frm"], 2) >= 3 or (i and links[i - 1] == net.opposite(links[i])):
            break
    return distance


def through(net, links, k, next_stop, needed, degree, ways):
    """Stay on the existing route, short of the next station and within this platform."""
    path = []
    for i in range(k + 1, next_stop):
        link = net.links[links[i]]
        if (degree.get(link["frm"], 2) >= 3 or link["boundary"] or links[i] == net.opposite(links[i - 1])
                or (ways and link["way"] not in ways)):
            break
        path.append(links[i])
        needed -= link["length"]
        if needed <= 0:
            break
    return path


def position_trains(schedule, network, vehicles, tables, osm_net, clearance):
    facilities = schedule.find("transitStops")
    stops = {f.get("id"): f for f in facilities}
    nodes = {n.get("id"): n for n in network.find("nodes")}
    net = G.Net({e.get("id"): G.link_info(e) for e in network.find("links")})
    degree = {r["node_id"]: int(r["degree"]) for r in G.rows(tables / "A04/node_degree.csv")}
    platforms = G.platforms(tables)
    specs = fleet.read(vehicles)
    moves = []
    raw = None
    for line in schedule.iter("transitLine"):
        name = line.get("name")
        length = fleet.choose(specs, line.get("id"), name)[0]
        for route in line.findall("transitRoute"):
            track = route.find("route")
            links = [e.get("refId") for e in track]
            calls = route.find("routeProfile").findall("stop")
            positions = []
            cursor = 0
            for call in calls:
                lid = stops[call.get("refId")].get("linkRefId")
                cursor = links.index(lid, cursor)
                positions.append(cursor)
            # Inserting a turnback leaves all earlier positions valid.
            for i in range(len(calls) - 2, 0, -1):
                k = positions[i]
                head = links[k]
                if net.links[head]["boundary"] or k == positions[i + 1]:
                    continue
                inside = standing_room(net, links, k, degree)
                if inside >= length:
                    continue
                old = stops[calls[i].get("refId")]
                base = old.get("id").split(".link:")[0]
                ways = platforms.get(base)
                needed = length + clearance - inside
                reversal = links[k + 1] == net.opposite(head)
                if reversal:
                    # Unnumbered rural turnbacks can continue on the same mapped
                    # way, never through a junction or onto a parallel track.
                    if not ways:
                        ways = {net.links[head]["way"]}
                    if raw is None:
                        eligible = set().union(*(platforms.get(fid.split(".link:")[0], ()) for fid in stops))
                        eligible.update(net.links[f.get("linkRefId")]["way"] for f in stops.values()
                                        if f.get("linkRefId") in net.links)
                        raw, osm_links, osm_nodes = G.platform_net(osm_net, eligible)
                    if head not in raw.links:
                        continue
                    path = extension(raw, head, needed, degree, ways)
                    if not path:
                        continue
                    turn = path + [raw.opposite(e) for e in reversed(path)]
                    for j, lid in enumerate(turn, k + 1):
                        if lid not in net.links:
                            link = raw.links[lid]
                            for node in (link["frm"], link["to"]):
                                if node not in nodes:
                                    nodes[node] = osm_nodes[node]
                                    network.find("nodes").append(nodes[node])
                            network.find("links").append(osm_links[lid])
                            net.links[lid] = link
                            net.out[link["frm"]].append(lid)
                        track.insert(j, ET.Element("link", refId=lid))
                else:
                    path = through(net, links, k, positions[i + 1], needed, degree, ways)
                    if not path:
                        continue
                target = path[-1]
                fid = f"{base}.link:{target}"
                if fid not in stops:
                    node = nodes[net.links[target]["to"]]
                    attrs = dict(old.attrib, id=fid, linkRefId=target, x=node.get("x"), y=node.get("y"))
                    stops[fid] = ET.SubElement(facilities, "stopFacility", attrs)
                calls[i].set("refId", fid)
                moved = sum(net.links[e]["length"] for e in path)
                moves.append(dict(route=route.get("id"), stop=base, old_link=head, new_link=target,
                                  length=length, inside=inside, advance=moved, reversal=reversal,
                                  departures=len(route.find("departures"))))
    return moves


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for name in ("schedule_in", "network_in", "schedule_out", "network_out"):
        ap.add_argument(name)
    ap.add_argument("--vehicles", required=True, type=Path)
    ap.add_argument("--tables", type=Path, default=G.INPUT / "tables")
    ap.add_argument("--osm-net", type=Path, default=G.INPUT / "tmp/network_osm.xml.gz")
    ap.add_argument("--clearance", type=float, default=10)
    ap.add_argument("--csv", type=Path)
    ap.add_argument("--json", type=Path)
    args = ap.parse_args()
    schedule, network = G.read_xml(args.schedule_in), G.read_xml(args.network_in)
    moves = position_trains(schedule, network, args.vehicles, args.tables, args.osm_net, args.clearance)
    G.write_xml(schedule, args.schedule_out)
    G.write_xml(network, args.network_out)
    if args.csv:
        with args.csv.open("w", newline="") as f:
            if moves:
                writer = csv.DictWriter(f, fieldnames=moves[0])
                writer.writeheader()
                writer.writerows(moves)
    summary = dict(moves=len(moves), reversals=sum(m["reversal"] for m in moves),
                   calls=sum(m["departures"] for m in moves),
                   turning_calls=sum(m["departures"] for m in moves if m["reversal"]))
    if args.json:
        args.json.write_text(json.dumps(summary, indent=2) + "\n")
    print(summary)


if __name__ == "__main__":
    main()
