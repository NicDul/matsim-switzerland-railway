"""Compatibility import for the standalone route solver. Platform placement now lives in fix_stops."""

if __package__:
    from .stoplib import DOCTYPE as DOCTYPE
else:
    from stoplib import DOCTYPE as DOCTYPE
