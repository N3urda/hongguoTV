"""Fixture-only validation of optional per-thread CPU clocks, not GPU timers."""
import argparse
import json
import time
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--output', type=Path, required=True)
p.add_argument('--require-clock', action='store_true')
a = p.parse_args()
checks = []


def get(path='state?brief=true'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = s['thread_cpu_trace']
try:
    get('control?tracePerformance=true&traceThreadCpu=true&brief=true')
    time.sleep(.25)
    get('reset?brief=true')
    time.sleep(1.25)
    sample = get('metrics')
    assert sample['thread_cpu_trace'] and sample['window_active'] and sample['keepAwake']
    rows = [r for r in sample['motion_frames_ms'] if r.get('cpu_at_ms') is not None]
    if a.require_clock:
        assert len(rows) >= 10
    if rows:
        assert all(r['cpu_on_gui'] for r in rows)
        checks.append('GUI CPU clocks are sampled on the GUI thread')
        for x, y in zip(rows, rows[1:]):
            cpu = y['cpu_at_ms'] - x['cpu_at_ms']
            wall = y['at'] - x['at']
            assert 0 <= cpu <= wall + 1, (cpu, wall)
        checks.append('GUI CPU deltas are nonnegative and bounded by elapsed time')
        names = ['cpu_begin', 'cpu_sync_begin', 'cpu_sync_end', 'cpu_render_begin', 'cpu_render_end', 'cpu_end']
        spans = [r for r in sample['frame_spans_ms'] if all(r.get(k) is not None for k in names)]
        assert len(spans) >= 10
        for r in spans:
            assert r['cpu_same_thread']
            values = [r[k] for k in names]
            assert values == sorted(values)
            assert 0 <= r['cpu_end'] - r['cpu_begin'] <= r['end'] - r['begin'] + 1
        checks.append('Render phases use one monotonic thread CPU clock')
        checks.append('Render CPU time is bounded by the matching frame elapsed time')
    else:
        checks.append('Unsupported thread CPU clocks report missing data')
    get('control?traceThreadCpu=false&brief=true')
    time.sleep(.2)
    get('reset?brief=true')
    time.sleep(.3)
    disabled = get('metrics')
    assert disabled['motion_frames_ms'] and disabled['frame_spans_ms']
    assert not any('cpu_at_ms' in r for r in disabled['motion_frames_ms'])
    assert not any('cpu_begin' in r for r in disabled['frame_spans_ms'])
    checks.append('Disabled CPU tracing emits no CPU samples')
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps({'checks': checks, 'sample': sample, 'disabled': disabled}, indent=2))
    print('PASS', len(checks), 'thread CPU checks', flush=True)
finally:
    get('control?traceThreadCpu=' + str(original).lower() + '&brief=true')
