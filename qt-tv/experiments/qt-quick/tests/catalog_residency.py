"""Virtual catalog row residency and navigation; fixture only.

Uses an explicitly running opt-in probe, never installs or launches devices.
Checks logical navigation across unloaded rows and collapsed option groups.
"""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

parser = argparse.ArgumentParser(__doc__)
parser.add_argument('--url', default='http://127.0.0.1:54213/')
parser.add_argument('--output', type=Path, required=True)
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
while get()['modalDepth'] or get()['opened']:
    key(16777216)
wait(lambda s: s['progress'] == 0)
get('control?virtualCatalog=true&asynchronousCatalog=false')
try:
    select('browse')
    wait(lambda s: s['focusedId'] == 'search-input')
    act('focus', 'browse-filter')
    key(16777221)
    wait(lambda s: any(n['id']=='filter-0-0' for n in s['focusTargets']))
    act('focus', 'filter-0-0')
    key(16777237)
    wait(lambda s: s['focusedId'].startswith('filter-1-'))
    key(16777235)
    wait(lambda s: s['focusedId'].startswith('filter-0-'))
    checks.append('Lazy search filters instantiate and preserve vertical navigation')
    select('rank')
    wait(lambda s: not s['loading'] and s['focusedId']=='catalog-card-0')
    act('focus', 'rank-filter')
    key(16777221)
    wait(lambda s: s['focusedId'].startswith('rank-panel-'))
    checks.append('Opening lazy rank filters enters the first condition')
    act('focus', 'rank-filter')
    key(16777221)
    act('focus', 'catalog-card-0')
    state = wait(lambda s: not s['loading'] and s['focusedId'] == 'catalog-card-0')
    assert 0 < state['catalogResidents'] < state['itemCount']
    checks.append('Only visible and buffered rank rows are instantiated')
    for index in range(1, 36):
        key(16777237)
        state = wait(lambda s: s['focusedId'] == 'catalog-card-' + str(index))
    checks.append('Down crosses residency and pagination boundaries without category focus')
    for index in range(34, -1, -1):
        key(16777235)
        wait(lambda s: s['focusedId'] == 'catalog-card-' + str(index))
    checks.append('Up crosses recycled rows back to the first result')
    act('focus', 'catalog-card-47')
    state = wait(lambda s: s['focusedId'] == 'catalog-card-47')
    checks.append('Explicit navigation materializes a remote row synchronously')
    key(16777236)
    state = wait(lambda s: s['focusedId'] == 'rank-detail-47')
    key(16777235)
    wait(lambda s: s['focusedId'] == 'rank-detail-46')
    key(16777237)
    wait(lambda s: s['focusedId'] == 'rank-detail-47')
    key(16777234)
    wait(lambda s: s['focusedId'] == 'catalog-card-47')
    checks.append('Details stay in the detail column; left returns to the single play action')
    key(16777221)
    wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading']
         and not s['mediaError'] and s['decodedFrames'] > 5 and s['videoPosition'] > 500)
    assert get()['playingId'] == '8100000000000000047'
    checks.append('Recycled row opens the correct video')
    for _ in range(8):
        if not get()['opened']: break
        key(16777216)
    assert not get()['opened'], 'Playback could not dismiss controls and return'
    wait(lambda s: s['progress'] == 0 and s['focusedId'] == 'catalog-card-47')
    checks.append('Reverse morph keeps source row and restores its action focus')
    select('latest')
    wait(lambda s: not s['loading'] and s['focusedId']=='catalog-card-0')
    act('focus', 'new-view-1')
    key(16777221)
    wait(lambda s: not s['loading'] and any(n['id']=='calendar-date-0' for n in s['focusTargets']))
    act('focus', 'catalog-card-23')
    wait(lambda s: s['focusedId']=='catalog-card-23' and s['itemCount']>=48)
    key(16777237)
    wait(lambda s: s['focusedId']=='catalog-card-24')
    checks.append('Calendar row navigation materializes the next publication row')
    select('rank')
    wait(lambda s: s['focusedId']=='catalog-card-0')
    act('focus', 'rank-source-1')
    key(16777221)
    wait(lambda s: any(n['id']=='radar-refresh' for n in s['focusTargets']) and s['catalogResidents']>0)
    act('focus', 'catalog-card-23')
    wait(lambda s: s['focusedId']=='catalog-card-23')
    key(16777235)
    wait(lambda s: s['focusedId']=='catalog-card-22')
    checks.append('Radar logical navigation follows adjacent row indices')
    select('home')
    wait(lambda s: s['focusedId'] == 'home-card-0')
    print('PASS', len(checks), 'catalog residency checks', flush=True)
finally:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
