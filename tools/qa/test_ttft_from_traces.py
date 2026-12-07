import json
import os
import tempfile
import unittest
from pathlib import Path

from ttft_from_traces import collect, percentile, read_requests, render, split_requests, stats, timed


class TtftFromTracesTest(unittest.TestCase):
    def test_percentile_interpolates_between_closest_ranks(self):
        self.assertEqual(25.0, percentile([10, 20, 30, 40], 50))
        self.assertEqual(38.5, percentile([10, 20, 30, 40], 95))
        self.assertEqual(7.0, percentile([7], 95))

    def test_stats_rounds_to_milliseconds_and_is_empty_aware(self):
        self.assertEqual({'n': 4, 'p50': 25, 'p95': 39, 'avg': 25}, stats([40, 10, 30, 20]))
        self.assertEqual({'n': 3, 'p50': 20, 'p95': 30, 'avg': 20}, stats([10, 31, 20]))
        self.assertIsNone(stats([]))

    def test_timed_ignores_missing_negative_and_non_numeric_values(self):
        self.assertEqual(120, timed({'first_delta_ms': 120}))
        self.assertIsNone(timed({}))
        self.assertIsNone(timed({'first_delta_ms': -1}))
        self.assertIsNone(timed({'first_delta_ms': '120'}))
        self.assertIsNone(timed({'first_delta_ms': True}))

    def test_split_separates_first_and_later_root_requests_and_keeps_children_only_in_all(self):
        events = [
            {'type': 'request', 'agent': 'root', 'first_delta_ms': 900},
            {'type': 'request', 'agent': 'child:a', 'first_delta_ms': 500},
            {'type': 'request', 'agent': 'root', 'first_delta_ms': -1},     # empty answer: not timed
            {'type': 'request', 'agent': 'root', 'first_delta_ms': 200},
            {'type': 'request', 'agent': 'root', 'first_delta_ms': 210},
        ]
        first, later, everything = split_requests(events)
        self.assertEqual(900, first)
        self.assertEqual([200, 210], later)
        self.assertEqual([900, 500, 200, 210], everything)
        # A trace that never got a text delta from the root agent has no "first"
        self.assertEqual((None, [], [300]), split_requests(
            [{'type': 'request', 'agent': 'child:x', 'first_delta_ms': 300},
             {'type': 'request', 'agent': 'root', 'first_delta_ms': -1}]))

    def test_read_requests_keeps_only_request_events_in_file_order(self):
        lines = [
            json.dumps({'type': 'init', 'subtype': 'init'}),
            json.dumps({'type': 'request', 'agent': 'root', 'first_delta_ms': 100, 'ts': 1}),
            'not json at all',
            json.dumps({'type': 'assistant', 'message': {'content': 'x'}}),
            json.dumps([1, 2, 3]),
            json.dumps({'type': 'request', 'agent': 'root', 'first_delta_ms': 90, 'ts': 2}),
            '',
        ]
        with tempfile.TemporaryDirectory() as directory:
            trace = Path(directory).resolve().joinpath('traces', 'case.jsonl')
            trace.parent.mkdir(parents=True)
            trace.write_text('\n'.join(lines) + '\n{"type": "request", "agent": "ro', encoding='utf-8')
            events = read_requests(trace)
        self.assertEqual([100, 90], [timed(event) for event in events])

    def test_render_aggregates_per_run_directories_into_one_total(self):
        def case(name, first, later):
            body = [{'type': 'request', 'agent': 'root', 'first_delta_ms': first}]
            body += [{'type': 'request', 'agent': 'root', 'first_delta_ms': value} for value in later]
            body += [{'type': 'request', 'agent': 'child:c', 'first_delta_ms': 999}]
            return '\n'.join(json.dumps(event) for event in body) + '\n'

        original = os.getcwd()
        with tempfile.TemporaryDirectory() as directory:
            try:
                os.chdir(directory)   # render prints the report directory as given; keep the temp path relative
                root = Path(directory)
                (root / 'bench-report' / 'traces').mkdir(parents=True)
                (root / 'bench-report' / 'traces' / 'single.jsonl').write_text(case('single', 800, [300]), encoding='utf-8')
                (root / 'quality-report' / 'run-1' / 'traces').mkdir(parents=True)
                (root / 'quality-report' / 'run-1' / 'traces' / 'merge.jsonl').write_text(case('merge', 700, [100, 300, 500]), encoding='utf-8')
                (root / 'quality-report' / 'run-2' / 'traces').mkdir(parents=True)
                (root / 'quality-report' / 'run-2' / 'traces' / 'merge.jsonl').write_text(case('merge', 600, [200, 400]), encoding='utf-8')
                (root / 'quality-report' / 'run-2' / 'results.json').write_text('{}', encoding='utf-8')
                (root / 'quality-report' / 'run-2' / 'traces' / 'tool.jsonl').write_text(
                    json.dumps({'type': 'request', 'agent': 'root', 'first_delta_ms': -1}) + '\n', encoding='utf-8')

                rows = collect('quality-report')
                self.assertEqual(['run-1/traces/merge.jsonl', 'run-2/traces/merge.jsonl', 'run-2/traces/tool.jsonl'],
                                 [row[0] for row in rows])

                text = render(['bench-report', 'quality-report'])
            finally:
                os.chdir(original)

        # first: 800, 700, 600 -> p50 700, p95 790, avg 700
        # later: 300 | 100,300,500 | 200,400 -> n=6, sorted 100,200,300,300,400,500 -> p50 300, p95 475, avg 300
        # all: every timed request incl. the child 999 of each non-empty trace (3 traces) -> n=12
        total = [line for line in text.splitlines() if line.strip().startswith('TOTAL')][0]
        self.assertIn('TOTAL (4 traces)', total)
        self.assertIn('3/700 / 790/700', total)
        self.assertIn('6/300 / 475/300', total)
        self.assertIn('12/550 / 999/575', total)
        self.assertIn('run-2/traces/tool.jsonl', text)
        self.assertTrue(all(ord(char) < 128 for char in text), 'output must stay ASCII for GBK consoles')


if __name__ == '__main__':
    unittest.main()
