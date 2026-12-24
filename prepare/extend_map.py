"""Add the railway ways of other OSM extracts to the rail map, for trains that leave it.

    uv run --no-project --python 3.12 --with osmium==4.4.0 python prepare/extend_map.py \\
        <rail.osm.pbf> <out.osm.pbf> <extract.osm.pbf> ...

This adds every way with a ``railway`` tag of each extract, with its nodes and their tags. Relations
are not added. An object already in the map is kept as it is there, so the old map is a subset of
the new one. The 2027 map got the Bas-Rhin extract this way, for the trains from Basel to Strasbourg.

Use --rhin-rhone with the Franche-Comté and Bourgogne extracts, in that order, to add
only the missing lines for the Paris–Dijon–Basel service. The base already contains
part of the high-speed line. Retain its objects including the shared junction nodes.
"""
import argparse

import osmium as osm


# SNCF line references, including the connections at both ends of the LGV.
RHIN_RHONE = ({"14000", "14330", "1000"}, {"850000"})


def copy(o):
    """A copy that outlives the reader's buffer."""
    common = dict(id=o.id, version=o.version, visible=o.visible, changeset=o.changeset, timestamp=o.timestamp,
                  uid=o.uid, user=o.user, tags={t.k: t.v for t in o.tags})
    if o.is_node():
        return osm.osm.mutable.Node(location=(o.location.lon, o.location.lat), **common)
    if o.is_way():
        return osm.osm.mutable.Way(nodes=[n.ref for n in o.nodes], **common)
    return osm.osm.mutable.Relation(members=[(m.type, m.ref, m.role) for m in o.members], **common)


def main(base, target, extracts, line_refs=None):
    if line_refs is not None and len(line_refs) != len(extracts):
        raise ValueError("Expected one set of line references per extract")
    nodes, ways, relations = {}, {}, {}
    for o in osm.FileProcessor(base):
        store = nodes if o.is_node() else ways if o.is_way() else relations
        store[o.id] = copy(o)
    old = len(nodes), len(ways), len(relations)
    for i, extract in enumerate(extracts):
        refs = None if line_refs is None else line_refs[i]
        found = set()
        needed = set()
        for w in osm.FileProcessor(extract, osm.osm.WAY):
            if refs is not None:
                if w.tags.get("railway") != "rail" or w.tags.get("ref") not in refs:
                    continue
                found.add(w.tags["ref"])
            if "railway" in w.tags and w.id not in ways:
                ways[w.id] = copy(w)
                needed.update(n.ref for n in w.nodes)
        if refs is not None and refs - found:
            raise ValueError(f"Missing lines {sorted(refs - found)} in {extract}")
        for n in osm.FileProcessor(extract, osm.osm.NODE):
            if n.id in needed and n.id not in nodes:
                nodes[n.id] = copy(n)
        if missing := needed - nodes.keys():
            raise ValueError(f"{extract} omits {len(missing)} nodes needed by the added ways")
    with osm.SimpleWriter(target) as out:
        for store in (nodes, ways, relations):
            for key in sorted(store):
                out.add(store[key])
    print(f"nodes {old[0]} -> {len(nodes)}, ways {old[1]} -> {len(ways)}, relations {old[2]} -> {len(relations)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("base")
    parser.add_argument("target")
    parser.add_argument("extracts", nargs="+")
    parser.add_argument("--rhin-rhone", action="store_true", help="Provide Franche-Comté then Bourgogne")
    args = parser.parse_args()
    if args.rhin_rhone and len(args.extracts) != 2:
        parser.error("--rhin-rhone requires the Franche-Comté and Bourgogne extracts")
    main(args.base, args.target, args.extracts, RHIN_RHONE if args.rhin_rhone else None)
