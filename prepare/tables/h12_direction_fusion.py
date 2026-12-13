"""Infer preferred rail direction from tags, train routes and the position of parallel tracks."""

from __future__ import annotations

from collections import Counter, defaultdict


F, B, BOTH, UNKNOWN = "forward", "backward", "both", "unknown"


def running_side(ways, geometry, routes):
    # The geometry table assumes left-hand running. Learn the convention from
    # high-confidence tracks with independent service or operator directions.
    # A line can run on a different side from the rest of its operator's network.
    votes = defaultdict(Counter)
    for w in ways:
        key = w["way_id"]
        operator = w["operator"]
        if not operator or key not in geometry:
            continue
        geom = geometry[key]
        tag = w["preferred_direction"] or routes.get(key, (None, 0))[0]
        if (
            tag not in (F, B)
            or geom["direction"] not in (F, B)
            or float(geom["confidence"]) < 0.9
        ):
            continue
        right = tag != geom["direction"]
        votes[operator][right] += 1
        if w["ref"]:
            votes[operator, w["ref"]][right] += 1
    # A handful of switches can point either way. Require at least five
    # pieces of track on the prevailing side, with a two-to-one majority.
    return {
        key: v[True] > v[False]
        for key, v in votes.items()
        if max(v.values()) >= 5 and max(v.values()) >= 2 * min(v[True], v[False])
    }


def direction(w, geom, route, right):
    tag = w["preferred_direction"]
    usage, count = route
    side = geom.get("direction")
    if right and side in (F, B):
        side = B if side == F else F
    confidence = float(geom.get("confidence", 0))
    if tag in (F, B, BOTH):
        if (
            tag != BOTH
            and usage == side
            and side in (F, B)
            and tag != side
            and count >= 5
            and confidence >= 0.5
        ):
            return side, 0.90, "relations"
        return tag, 0.95, "tag"
    if w["oneway"] == "yes":
        return F, 0.85, "tag"
    if usage == BOTH and w["bidirectional"] in ("regular", "possible"):
        return BOTH, 0.85, "tag"
    if usage in (F, B):
        return usage, min(0.95, 0.8 + count * 0.05), "relations"
    single = float(geom.get("share_no_partner", 1)) >= 0.5
    if usage == BOTH:
        if single:
            return BOTH, 0.90, "relations"
        if side in (F, B) and confidence >= 0.90:
            return side, confidence * 0.9, "geometry"
        return BOTH, 0.55, "relations"
    if side in (F, B) and confidence >= 0.9:
        return side, min(0.95, confidence), "geometry"
    if side == BOTH and single:
        return BOTH, 0, "geometry"
    return UNKNOWN, 0, "none"
