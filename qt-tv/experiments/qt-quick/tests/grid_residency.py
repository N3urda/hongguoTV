"""Grid viewport residency, logical navigation, morph retention and probe observation; fixture only."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

parser = argparse.ArgumentParser(__doc__)
parser.add_argument('--url', default='http://127.0.0.1:54213/')
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--hold-trace', action='store_true', help='Keep diagnostic wake held during a long TV session')
args = parser.parse_args()
checks = []


def get(path='state'):
    return json.load(urllib.request.urlopen(args.url.rstrip('/') + '/' + path, timeout=12))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))


def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        state = get()
        if test(state):
            return state
        time.sleep(.06)
    raise AssertionError({k: state.get(k) for k in ['section', 'focusedId', 'focusedLayer', 'loading', 'modalDepth']})


def key(code):
    act('key', code)
    time.sleep(.2)


def select(section):
    act('focus', 'side-' + section)
    wait(lambda s: s['focusedId'] == 'side-' + section)
    key(16777221)


state = get()
assert str(state['playingId']).startswith('810000000000000'), 'Explicit fixture required'
assert not state['opened'] and not state['modalDepth']
original = {k: state[k] for k in ['virtualCatalog', 'virtualCatalogGrid', 'tracePerformance']}
try:
    get('control?virtualCatalog=true&virtualCatalogGrid=true&tracePerformance=' + str(args.hold_trace).lower())
    # The first assertion measures a cold grid, independently of route pooling.
    select('settings')
    wait(lambda s:s['section']=='settings' and not s['loading'])
    before = get()
    select('latest')
    state = wait(lambda s:s['section']=='latest' and not s['loading'] and s['focusedId']=='catalog-card-0')
    cols = state['catalogColumns']
    assert cols >= 2 and 0 < state['catalogResidents'] < state['itemCount'], state['catalogResidents']
    assert state['catalogCreates']-before['catalogCreates']==state['catalogResidents'], 'Initial layout created then retired hidden cards'
    checks.append('Only the viewport and buffered grid rows are instantiated')
    for index in range(cols, 96, cols):
        wait(lambda s:s['itemCount']>index)
        act('key', 16777237)
        state = wait(lambda s:s['focusedId']=='catalog-card-'+str(index))
        assert state['catalogResidents'] <= cols * 6 + 3
    checks.append('Repeated Down crosses unloaded rows and all pagination boundaries')
    last_row = (95 // cols) * cols
    for index in range(last_row+1, 96):
        act('key', 16777236)
        wait(lambda s:s['focusedId']=='catalog-card-'+str(index))
    act('key', 16777237)
    assert get()['focusedId']=='catalog-card-95'
    checks.append('Last-row Right and Down boundaries do not wrap')
    for index in range(95-cols, -1, -cols):
        act('key', 16777235)
        wait(lambda s:s['focusedId']=='catalog-card-'+str(index))
    act('key', 16777235)
    wait(lambda s:s['focusedLayer']=='page' and not s['focusedId'].startswith('catalog-card-'))
    checks.append('Up returns through the same column to the page controls')
    act('focus','catalog-card-0');act('key',16777234)
    wait(lambda s:s['focusedId']=='side-latest')
    checks.append('First-column Left enters the sidebar')
    act('focus','catalog-card-95')
    wait(lambda s:s['focusedId']=='catalog-card-95')
    key(16777221)
    state=wait(lambda s:s['opened'] and s['progress']==1 and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames']>5)
    assert state['playingId']=='8100000000000000095'
    checks.append('A materialized remote cover opens the correct video')
    for _ in range(8):
        if not get()['opened']:break
        key(16777216)
    wait(lambda s:s['progress']==0 and not s['opened'] and s['focusedId']=='catalog-card-95')
    checks.append('Reverse morph restores the pinned source cover')
    import base64
    for flag in [False,True]:
        get('control?virtualCatalogGrid='+str(flag).lower());time.sleep(1.5)
        state=get()
        if not flag:
            assert state['catalogResidents']==96
        else:
            assert state['catalogResidents']<=cols*6+3
        args.output.parent.mkdir(parents=True, exist_ok=True)
        shot=get('screenshot?full=true')
        (args.output.parent/('grid-'+str(flag)+'.png')).write_bytes(base64.b64decode(shot['png']))
    checks.append('Grid residency can be compared against eager construction')
    select('rank')
    act('activate','')
    wait(lambda s:s['section']=='rank' and not s['loading'] and s['window_active'])
    if args.hold_trace:
        assert get()['keepAwake']
        checks.append('Diagnostic tracing holds screen wake while playback is paused')
    else:
        assert not get()['keepAwake']
        get('control?tracePerformance=true');assert get()['keepAwake']
        get('control?tracePerformance=false');assert not get()['keepAwake']
        checks.append('Foreground diagnostic tracing alone holds and releases screen wake')
    act('search','fixture-grid-observation')
    wait(lambda s:s['section']=='browse' and not s['loading'] and any(n['id']=='search-input' for n in s['focusTargets']))
    checks.append('Observed section follows direct Store search routing')
    act('focus','clear-search');key(16777221)
    wait(lambda s:not s['loading'] and any(n['id']=='browse-filter' for n in s['focusTargets']))
    checks.append('Clearing the observed search restores discovery filters')
    select('home');wait(lambda s:s['focusedId']=='home-card-0')
    print('PASS',len(checks),'grid residency checks',flush=True)
finally:
    get('control?'+urllib.parse.urlencode({k:str(v).lower() for k,v in original.items()}))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks,ensure_ascii=False,indent=2))
