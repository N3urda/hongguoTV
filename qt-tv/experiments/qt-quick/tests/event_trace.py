"""Fixture-only opt-in event timing lifecycle; this is not a GPU profiler."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--output', type=Path, required=True)
a = p.parse_args()
checks = []


def get(path='state?brief=true'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=15))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value), brief='true')))


def wait(predicate):
    end = time.monotonic() + 30
    while time.monotonic() < end:
        s = get()
        if predicate(s):
            return s
        time.sleep(.06)
    raise AssertionError(s)


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
assert not s['opened'] and not s['modalDepth'], 'Start outside playback and dialogs'
original = s['event_trace']
try:
    get('control?tracePerformance=true&traceEvents=true&brief=true')
    act('section', 'latest')
    wait(lambda s: s['section'] == 'latest' and not s['loading'])
    time.sleep(.5)
    get('reset?brief=true')
    act('focus', 'side-rank')
    get('key?code=16777221&brief=true')
    wait(lambda s: s['section'] == 'rank' and s['focusedId'] == 'catalog-card-0' and not s['loading'])
    time.sleep(.5)
    enabled = get('metrics')
    events = enabled['slow_gui_events']
    assert enabled['event_trace'] and events and len(events) <= 256
    checks.append('Explicitly enabled event tracing records bounded slow GUI events')
    for event in events:
        duration = event['end'] - event['begin']
        assert duration >= 7.999 and event['begin'] >= 0
        assert event['depth'] >= 0 and event['receiver']
        assert event['end'] <= enabled['snapshot_ms'] + 1
        if event['cpu_ms'] is not None:
            assert 0 <= event['cpu_ms'] <= duration + 1
    checks.append('Event wall and thread CPU spans use sane aligned clocks')
    keys = enabled['gui_key_events']
    assert keys and len(keys) <= 128
    for event in keys:
        duration = event['end'] - event['begin']
        assert duration >= 0 and 0 <= event['begin'] <= event['end'] <= enabled['snapshot_ms'] + 1
        if event['cpu_ms'] is not None:
            assert 0 <= event['cpu_ms'] <= duration + 1
    checks.append('Window key costs include complete bounded handler timings')
    get('control?traceEvents=false&brief=true')
    get('reset?brief=true')
    act('section', 'latest')
    wait(lambda s: s['section'] == 'latest' and not s['loading'])
    time.sleep(.5)
    disabled = get('metrics')
    assert not disabled['event_trace'] and not disabled['slow_gui_events'] and not disabled['gui_key_events']
    checks.append('Disabled tracing and reset leave no event records')
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(dict(checks=checks, enabled=enabled, disabled=disabled), indent=2))
    print('PASS', len(checks), 'event timing checks', flush=True)
finally:
    get('control?traceEvents=' + str(original).lower() + '&brief=true')
