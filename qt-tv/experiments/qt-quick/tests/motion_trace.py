"""Fixture-only animation-step telemetry, input timing and observer isolation."""
import argparse
import json
import math
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--output', type=Path, required=True)
a = p.parse_args()
checks = []

def get(path='state'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))

def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value), brief='true')))

def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        s = get('state?brief=true')
        if test(s):
            return s
        time.sleep(.06)
    raise AssertionError({k: s.get(k) for k in ['section', 'focusedId', 'opened']})

s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original_trace, original_motion, original_animations = s['tracePerformance'], s['motion_trace'], s['animations']
try:
    while get('state?brief=true')['opened'] or get('state?brief=true')['modalDepth']:
        act('key', 16777216)
        time.sleep(.4)
    act('animations', 'true')
    act('section', 'home')
    wait(lambda s: s['section'] == 'home' and not s['loading'])
    act('focus', 'home-card-0')
    get('control?tracePerformance=true&motionTrace=false&brief=true')
    get('reset?brief=true')
    get('key?code=16777236&brief=true')
    wait(lambda s: s['focusedId'] == 'home-card-1')
    time.sleep(.3)
    m = get('metrics')
    assert m['gui_ticks_ms'] and m['motion_frames_ms']
    assert all(x['steps'] == 0 and x['dt_ms'] == 0 for x in m['motion_frames_ms'])
    checks.append('GUI trace remains active while spring observation is disabled')
    get('control?motionTrace=true&brief=true')
    get('reset?brief=true')
    posted = get('key?code=16777236&brief=true')
    wait(lambda s: s['focusedId'] == 'home-card-2')
    time.sleep(.3)
    m = get('metrics')
    active = [x for x in m['motion_frames_ms'] if x['steps'] > 0]
    assert active and any(x['dt_ms'] > 0 for x in active)
    assert all(math.isfinite(x['dt_ms']) and x['dt_ms'] >= 0 for x in active)
    checks.append('Motion samples record the dt used by active SpringValue drivers')
    starts = [x for x in m['motion_starts'] if x['label'] == 'card-home-card-2:1']
    assert starts and all(x['wait_ms'] >= 0 and x['dt_ms'] >= 0 for x in starts)
    checks.append('Named first steps identify the actual focused control')
    times = [x['at'] for x in m['motion_frames_ms']]
    assert times == sorted(times) and all(t in m['gui_ticks_ms'] for t in times)
    checks.append('Motion observations share the GUI frame clock')
    events = [x for x in m['input_events'] if x['on_window'] and x['pressed'] and x['key'] == 16777236 and x['at_ms'] >= posted['key_posted_at_ms']]
    assert events and 0 <= events[0]['at_ms'] - posted['key_posted_at_ms'] < 10000
    checks.append('Input enqueue and actual window dispatch have comparable timestamps')
    assert get('reset')['motion_frames_ms'] == []
    checks.append('Reset clears completed and pending motion observations')
    get('control?tracePerformance=false&motionTrace=true&brief=true')
    get('reset?brief=true')
    get('key?code=16777234&brief=true')
    wait(lambda s: s['focusedId'] == 'home-card-1')
    time.sleep(.25)
    m = get('metrics')
    assert not m['motion_trace'] and not m['gui_ticks_ms'] and not m['motion_frames_ms']
    checks.append('Turning off tracing leaves interaction operational without motion records')
    assert 'motion_frames_ms' not in get('state?brief=true')
    checks.append('Brief observations omit motion arrays')
    print('PASS', len(checks), 'motion trace checks')
finally:
    get('control?' + urllib.parse.urlencode(dict(tracePerformance=str(original_trace).lower(), motionTrace=str(original_motion).lower(), brief='true')))
    act('animations', str(original_animations).lower())
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
