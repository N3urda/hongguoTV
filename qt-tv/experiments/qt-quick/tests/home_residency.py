"""Recommendation pagination keeps existing Poster anchors; explicit fixture only."""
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
checks, snapshots = [], []


def get(path='state'):
    return json.load(urllib.request.urlopen(args.url.rstrip('/') + '/' + path, timeout=8))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=value)))


def wait(predicate):
    for _ in range(160):
        state = get()
        if predicate(state):
            return state
        time.sleep(.06)
    raise AssertionError({key: state.get(key) for key in ['focusedId', 'itemCount', 'opened', 'mediaError']})


def key(code):
    act('key', code)
    time.sleep(.18)


try:
    state = wait(lambda s: s['ready'] and bool(s['playingId']))
    assert str(state['playingId']).startswith('810000000000000'), 'Explicit fixture required'
    while get()['modalDepth'] or get()['opened']:
        key(16777216)
    wait(lambda s: s['progress'] == 0)
    act('section', 'browse')
    wait(lambda s: s['section'] == 'browse')
    act('section', 'home')
    wait(lambda s: s['itemCount'] >= 24 and not s['loading'])
    # Clear/cache replacement is allowed to create a new set; appending is not.
    act('focus', 'home-top-0')
    key(16777221)
    wait(lambda s: s['itemCount'] == 24 and not s['loading'])
    for index, count in [(11, 48), (35, 72), (59, 96)]:
        before = get()
        act('focus', 'home-card-' + str(index))
        state = wait(lambda s: s['itemCount'] == count)
        assert state['focusedId'] == 'home-card-' + str(index)
        assert state['homeDelegatesCreated'] - before['homeDelegatesCreated'] == 24
        assert state['homeDelegatesRemoved'] == before['homeDelegatesRemoved']
        snapshots.append({k: state[k] for k in ['itemCount', 'homeDelegatesCreated', 'homeDelegatesRemoved', 'focusedId']})
        checks.append(f'Append to {count} retains all prior delegates and focus')
    key(16777221)
    wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading'] and s['decodedFrames'] > 0)
    assert get()['playingId'] == '8100000000000000059'
    checks.append('Retained card opens the correct media and decodes video')
    while get()['opened']:
        key(16777216)
    wait(lambda s: s['progress'] == 0 and s['focusedId'] == 'home-card-59')
    checks.append('Reverse morph returns focus to the retained source card')
    act('focus', 'home-top-1')
    key(16777221)
    wait(lambda s: s['itemCount'] == 24 and not s['loading'])
    act('focus', 'home-card-0')
    wait(lambda s: s['focusedId'] == 'home-card-0')
    key(16777234)
    wait(lambda s: s['focusedId'] == 'side-home')
    checks.append('Channel replacement and first-card Left boundary remain usable')
finally:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(dict(checks=checks, snapshots=snapshots), ensure_ascii=False, indent=2))
print('PASS', len(checks))
