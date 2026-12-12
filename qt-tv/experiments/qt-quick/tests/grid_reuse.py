"""Fixture-only same-layout reuse, hidden stale data, playback identity and cancellation."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--fixture-url', default='http://127.0.0.1:54212/')
p.add_argument('--output', type=Path, required=True)
p.add_argument('--require-frames', action='store_true', help='Require decoded output on a foreground device')
a = p.parse_args()
checks = []

def get(path='state'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))

def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))

def fixture(**values):
    request = urllib.request.Request(a.fixture_url.rstrip('/') + '/__test/control', json.dumps(values).encode(), {'Content-Type': 'application/json'})
    return json.load(urllib.request.urlopen(request, timeout=5))

def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        s = get()
        if test(s):return s
        time.sleep(.06)
    raise AssertionError({k:s.get(k) for k in ['section','loading','itemCount','catalogResidents','focusedId','mediaError']})

def search():
    return act('search', 'fixture-reuse-' + str(time.time_ns()))

s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = s['reuseGridSlots']
fixture_state = json.load(urllib.request.urlopen(a.fixture_url.rstrip('/') + '/__test/state'))['data']
restore = {k:fixture_state[k] for k in ['list_delay','list_shift','fail_list','empty']}
try:
    while get()['opened'] or get()['modalDepth']:
        act('key', 16777216);time.sleep(.4)
    get('control?reuseGridSlots=true&tracePerformance=true&asynchronousCatalog=false')
    fixture(list_delay=0, list_shift=0, fail_list=False, empty=False)
    act('section','settings');wait(lambda s:s['section']=='settings' and not s['loading'])
    act('section','latest');before=wait(lambda s:s['section']=='latest' and not s['loading'] and s['catalogResidents']>=18)
    fixture(list_delay=.6, list_shift=1)
    search();pending=get()
    assert pending['loading'] and pending['catalogResidents']==before['catalogResidents']
    assert not any(n['id'].startswith('catalog-card-') for n in pending['focusTargets'])
    checks.append('Old delegates remain resident but unavailable during loading')
    after=wait(lambda s:s['section']=='browse' and not s['loading'] and s['itemCount']==24 and s['catalogResidents']>0)
    created=after['catalogCreates']-before['catalogCreates']
    assert created < after['catalogResidents'], (created,after['catalogResidents'])
    checks.append({'check':'Grid route reuses existing delegates', 'created':created, 'residents':after['catalogResidents']})
    act('focus','catalog-card-0');act('key',16777221)
    wait(lambda s:s['opened'] and s['playingId']=='8100000000000000001')
    checks.append('Reused first card opens the new video identity')
    if a.require_frames:
        wait(lambda s:s['playingId']=='8100000000000000001' and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames']>=5)
        checks.append('New video produces decoded frames after pooled card entry')
    for _ in range(3):
        if not get()['opened']:break
        act('key',16777216);time.sleep(.4)
    wait(lambda s:not s['opened'] and s['progress']==0 and s['focusedId']=='catalog-card-0')
    checks.append('Reverse transition returns to the reused source card')
    fixture(fail_list=True)
    search();wait(lambda s:not s['loading'] and bool(s['catalogError']) and s['catalogResidents']==0)
    checks.append('Failed refresh discards stale content and exposes retry')
    fixture(fail_list=False,list_delay=0,list_shift=2)
    act('focus','catalog-retry');act('key',16777221)
    wait(lambda s:not s['loading'] and s['itemCount']==24 and s['catalogResidents']>0)
    checks.append('Retry rebuilds the grid after failure')
    fixture(empty=True)
    search();wait(lambda s:not s['loading'] and s['itemCount']==0 and s['catalogResidents']==0)
    checks.append('Empty success removes all stale delegates')
    fixture(empty=False,list_delay=.5,list_shift=0)
    search();act('section','rank')
    wait(lambda s:s['section']=='rank' and not s['loading'] and s['focusedId']=='catalog-card-0')
    time.sleep(.7)
    assert get()['section']=='rank' and get()['focusedId']=='catalog-card-0'
    checks.append('New row-layout route cancels pending grid commit without stealing focus')
    print('PASS',len(checks),'grid reuse checks')
finally:
    fixture(**restore)
    get('control?reuseGridSlots='+str(original).lower())
    a.output.parent.mkdir(parents=True,exist_ok=True)
    a.output.write_text(json.dumps(checks,ensure_ascii=False,indent=2))
