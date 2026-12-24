"""Input/output paths of the table builders.

`prepare/build_tables.py` calls :func:`configure` once, then imports the table modules, which read
the paths from here at import time.  Keeping the paths in one mutable module (instead of module
constants in every builder) is what lets the same code write into `matsim_input/tables/` or into a
scratch directory.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


@dataclass(frozen=True)
class Paths:
    """Absolute paths of every input and output of the pipeline."""

    root: Path          # repository root
    osm: Path           # rail map, tracks only
    pbf: Path           # the same map with route relations
    schedule: Path      # unmapped rail schedule
    network: Path       # pt2matsim network
    out: Path           # output directory; one sub-directory per table

    def table(self, name: str) -> Path:
        """Output directory of one table (`A01`, `A05`, `DIR`, ...), created on demand."""
        p = self.out / name
        p.mkdir(parents=True, exist_ok=True)
        return p


PATHS: Paths | None = None


def configure(osm: str | Path, pbf: str | Path, schedule: str | Path, network: str | Path,
              out: str | Path) -> Paths:
    """Set the global paths."""
    global PATHS
    PATHS = Paths(ROOT, *(Path(p).resolve() for p in (osm, pbf, schedule, network, out)))
    return PATHS


def get() -> Paths:
    if PATHS is None:
        raise RuntimeError("prepare.paths.configure() must be called before importing a table builder")
    return PATHS
