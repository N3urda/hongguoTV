"""Fixture-only visible grid readiness, overscan focus, cancellation and return."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--output', type=Path, required=True)
p.add_argument('--require-frames', action='store_true')
a = p.parse_args()
checks = []

def get(path='state'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))

def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))

def wait(test):
    end = time.monotonic() + 30
    while time.monotonic() < end:
        s = get()
        if test(s):
            return s
        time.sleep(.06)
    raise AssertionError({k: s.get(k) for k in ['section', 'loading', 'focusedId', 'catalogResidents', 'mediaError']})

def section(name):
    act('section', name)
    return wait(lambda s: s['section'] == name and not s['loading'])

s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = {k: s[k] for k in ['incubateOverscan', 'asynchronousCatalog']}
try:
    while get()['opened'] or get()['modalDepth']:
        act('key', 16777216)
        time.sleep(.4)
    get('control?incubateOverscan=true&asynchronousCatalog=false')
    section('settings')
    before = get()
    s = section('latest')
    cols = s['catalogColumns']
    ids = {n['id'] for n in s['focusTargets']}
    assert all('catalog-card-' + str(i) in ids for i in range(cols * 2)), ids
    assert s['catalogCreates'] - before['catalogCreates'] <= cols * 3
    checks.append('Both visible rows are available without waiting for offscreen incubation')
    s = wait(lambda s: s['catalogResidents'] == cols * 3)
    checks.append('Only one additional buffered row finishes in the background')
    # Repeat cold entry so the explicit target may still be incubating.
    section('settings')
    section('latest')
    index = cols * 3 - 1
    act('focus', 'catalog-card-' + str(index))
    wait(lambda s: s['focusedId'] == 'catalog-card-' + str(index))
    act('key', 16777221)
    wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading'] and not s['mediaError']
         and s['playingId'] == str(8100000000000000000 + index)
         and (not a.require_frames or s['decodedFrames'] > 5))
    checks.append('An explicit offscreen focus completes and opens the correct movie')
    for _ in range(8):
        if not get()['opened']:
            break
        act('key', 16777216)
        time.sleep(.4)
    wait(lambda s: not s['opened'] and s['progress'] == 0 and s['focusedId'] == 'catalog-card-' + str(index))
    checks.append('Reverse morph restores the pinned offscreen source')
    section('settings')
    section('latest')
    section('browse')
    section('settings')
    time.sleep(.4)
    s = get()
    assert s['section'] == 'settings' and s['catalogResidents'] == 0
    assert not any(n['id'].startswith('catalog-card-') for n in s['focusTargets'])
    checks.append('Superseded incubation leaves no resident cards or navigable stale controls')
    print('PASS', len(checks), 'overscan incubation checks')
finally:
    get('control?' + urllib.parse.urlencode({k: str(v).lower() for k, v in original.items()}))
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
