#!/usr/bin/env python3
"""Summarise first-token latency (TTFT) from Minion eval trace files.

    python ttft_from_traces.py REPORT_DIR [REPORT_DIR ...]

Reads every ``traces/*.jsonl`` below each report directory (``smoke-report``, ``bench-report``,
``quality-report`` with its per-run sub-directories) and prints, per trace and overall:

* first  -- the root agent's first request (the number ``results.json`` keeps as ``metrics.firstDeltaMs``)
* later  -- every later root request; this is where request prefix caching shows up
* all    -- every request of every agent (root + children)

Each cell is ``count / p50 / p95 / average`` of ``first_delta_ms``. Requests without a text delta
(``first_delta_ms`` < 0: empty or failed responses) are not timed but still count as requests in the
trace's own results. Read-only: prints to stdout and writes nothing.

Standard library only; runs on Python 3.7.6 (the Win7 intranet machines).
"""
import json
import sys
from pathlib import Path

TRACE_GLOB = "**/traces/*.jsonl"
LABEL_WIDTH = 44


def percentile(values, percent):
    """Linear interpolation between closest ranks. ``values`` must be sorted and non-empty."""
    rank = (len(values) - 1) * (percent / 100.0)
    low = int(rank)
    high = min(low + 1, len(values) - 1)
    if low == high:
        return float(values[low])
    return values[low] + (values[high] - values[low]) * (rank - low)


def millis(value):
    """Round non-negative milliseconds half up (Python's round() would turn 38.5 into 38)."""
    return int(value + 0.5)


def stats(values):
    """{n, p50, p95, avg} rounded to milliseconds, or None when there is nothing to time."""
    if not values:
        return None
    ordered = sorted(values)
    return {
        "n": len(ordered),
        "p50": millis(percentile(ordered, 50)),
        "p95": millis(percentile(ordered, 95)),
        "avg": millis(sum(ordered) / float(len(ordered))),
    }


def cell(values):
    s = stats(values)
    return "-" if s is None else "{}/{} / {}/{}".format(s["n"], s["p50"], s["p95"], s["avg"])


def timed(event):
    """The request's first-delta milliseconds, or None when it has none / is not a number."""
    value = event.get("first_delta_ms", -1)
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return value if value >= 0 else None


def read_requests(trace_file):
    """Every stream-json ``request`` event of one trace, in file (chronological) order."""
    events = []
    with open(str(trace_file), "r", encoding="utf-8", errors="replace") as source:
        for line in source:
            line = line.strip()
            if not line:
                continue
            try:
                event = json.loads(line)
            except ValueError:
                continue   # not JSON: a torn last line after a crash, or stray text
            if isinstance(event, dict) and event.get("type") == "request":
                events.append(event)
    return events


def split_requests(events):
    """(first root request, later root requests, requests of all agents); only the timed ones."""
    first = None
    later = []
    everything = []
    seen_root = False
    for event in events:
        delta = timed(event)
        if delta is None:
            continue
        everything.append(delta)
        if event.get("agent") == "root":
            if seen_root:
                later.append(delta)
            else:
                first = delta
                seen_root = True
    return first, later, everything


def collect(report_dir):
    """[(label, first, later, everything)] for every trace file under ``report_dir``, sorted by path."""
    root = Path(report_dir)
    rows = []
    for trace in sorted(root.glob(TRACE_GLOB)):
        label = trace.relative_to(root).as_posix()
        rows.append((label,) + split_requests(read_requests(trace)))
    return rows


def render(report_dirs):
    lines = []
    totals = {"first": [], "later": [], "all": []}
    traces = 0
    header = "{:<{w}}  {:>12}  {:>20}  {:>20}".format(
        "trace", "first(ms)", "later n/p50/p95/avg", "all n/p50/p95/avg", w=LABEL_WIDTH)
    for report_dir in report_dirs:
        rows = collect(report_dir)
        lines.append("")
        lines.append(report_dir)
        lines.append("  " + header)
        for label, first, later, everything in rows:
            lines.append("  {:<{w}}  {:>12}  {:>20}  {:>20}".format(
                label[-LABEL_WIDTH:], "-" if first is None else first,
                cell(later), cell(everything), w=LABEL_WIDTH))
            traces += 1
            if first is not None:
                totals["first"].append(first)
            totals["later"].extend(later)
            totals["all"].extend(everything)
    lines.append("")
    lines.append("  {:<{w}}  {:>12}  {:>20}  {:>20}".format(
        "TOTAL ({} traces)".format(traces),
        cell(totals["first"]), cell(totals["later"]), cell(totals["all"]), w=LABEL_WIDTH))
    return "\n".join(lines)


def main(argv):
    if len(argv) < 2:
        sys.stderr.write(__doc__)
        return 2
    for report_dir in argv[1:]:
        if not Path(report_dir).is_dir():
            sys.stderr.write("not a directory: {}\n".format(report_dir))
            return 2
    print(render(argv[1:]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
