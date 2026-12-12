"""Catalog pagination retains existing covers, navigation and morph anchors; fixture only."""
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
assert not state['opened'] and not state['modalDepth']
original = {k: state[k] for k in ['virtualCatalog', 'retainCatalogItems']}
try:
    # Eager residency isolates model retention from legitimate scroll eviction.
    get('control?virtualCatalog=false&retainCatalogItems=true')
    for section, start in [('latest', 7), ('rank', 17)]:
        select(section)
        wait(lambda s: s['section'] == section and not s['loading'] and s['itemCount'] == 24)
        for index, count in [(start, 48), (start + 24, 72), (start + 48, 96)]:
            before = get()
            act('focus', 'catalog-card-' + str(index))
            state = wait(lambda s: s['itemCount'] == count)
            assert state['focusedId'] == 'catalog-card-' + str(index)
            assert state['catalogCreates'] - before['catalogCreates'] == 24, (section, count, before['catalogCreates'], state['catalogCreates'])
            assert state['catalogRemoves'] == before['catalogRemoves'], (section, count)
            checks.append(section + ': append to ' + str(count) + ' creates only 24 and removes none')
        if section == 'latest':
            key(16777221)
            state = wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames'] > 5)
            assert state['playingId'] == '8100000000000000055'
            checks.append('Retained grid cover opens the correct source')
            for _ in range(8):
                if not get()['opened']: break
                key(16777216)
            wait(lambda s: not s['opened'] and s['progress'] == 0 and s['focusedId'] == 'catalog-card-55')
            checks.append('Reverse morph restores retained grid source focus')
    select('home')
    wait(lambda s: s['section'] == 'home' and s['focusedId'] == 'home-card-0')
    print('PASS', len(checks), 'catalog append checks', flush=True)
finally:
    get('control?' + urllib.parse.urlencode({k: str(v).lower() for k, v in original.items()}))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
