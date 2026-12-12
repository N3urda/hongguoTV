"""Fixture-only player button identity, live state and optional-season lifecycle."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--fixture', required=True)
p.add_argument('--output', type=Path, required=True)
a = p.parse_args()
checks = []


def get(path='state', brief=False):
    if brief:
        path += ('&' if '?' in path else '?') + 'brief=true'
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=15))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))), True)


def key(code):
    return get('key?code=' + str(code), True)


def wait(predicate):
    end = time.monotonic() + 35
    while time.monotonic() < end:
        s = get()
        if predicate(s):
            return s
        time.sleep(.06)
    raise AssertionError({k: s.get(k) for k in ['section', 'opened', 'focusedId', 'episode', 'mediaLoading', 'mediaError']})


def click(target):
    act('focus', target)
    wait(lambda s: s['focusedId'] == target)
    key(16777221)


def button(s, name):
    return next(x for group in s['playerControls'].values() for x in group if x['id'] == name)


def counts(s):
    return s['chromeButtonsCreated'], s['chromeButtonsRemoved']


def fixture(values=None):
    path = '/__test/state' if values is None else '/__test/control'
    request = a.fixture.rstrip('/') + path
    if values is not None:
        request = urllib.request.Request(request, json.dumps(values).encode(), {'Content-Type': 'application/json'})
    return json.load(urllib.request.urlopen(request, timeout=10))['data']


assert str(get()['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = fixture()['season_mode']
try:
    fixture({'season_mode': 'normal'})
    get('control?retainChromeButtons=true&tracePerformance=true', True)
    while get()['opened'] or get()['modalDepth']:
        key(16777216)
        time.sleep(.4)
    act('section', 'home')
    act('focus', 'home-card-0')
    wait(lambda s: s['playingId'] == '8100000000000000000' and not s['mediaLoading'] and not s['mediaError'])
    click('home-card-0')
    s = wait(lambda s: s['opened'] and s['progress'] == 1 and any(x['id'] == 'seasons' for x in s['playerControls']['content']))
    assert button(s, 'previous')['enabled'] is False and button(s, 'next')['enabled'] is True
    checks.append('Episode and optional series states are current at player entry')
    before = counts(s)
    for option, rate in [(3, 1.25), (2, 1)]:
        click('player-speed')
        wait(lambda s: s['modalDepth'] == 1)
        click('modal-1-option-' + str(option))
        s = wait(lambda s: s['modalDepth'] == 0 and s['playbackRate'] == rate and s['focusedId'] == 'player-speed')
        assert button(s, 'speed')['status'] == f'{rate:g}x'
        assert counts(s) == before
    checks.append('Speed status updates and restores focus without recreating buttons')
    start = button(s, 'favorite')['status']
    for attempt in range(2):
        click('player-favorite')
        expected = start if attempt else ('未收藏' if start == '已收藏' else '已收藏')
        s = wait(lambda s: button(s, 'favorite')['status'] == expected and s['focusedId'] == 'player-favorite')
        assert counts(s) == before
    checks.append('Favorite toggles update state and preserve button identity/focus')
    fixture({'season_mode': 'none'})
    click('player-next')
    s = wait(lambda s: s['episode'] == 2 and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames'] > 5)
    assert not any(x['id'] == 'seasons' for x in s['playerControls']['content'])
    assert button(s, 'previous')['enabled'] is True and button(s, 'episodes')['status'] == '2 / 80 集'
    assert s['focusedId'] == 'player-next'
    assert counts(s) == (before[0], before[1] + 1)
    checks.append('Next episode removes only the absent series button and preserves focus')
    fixture({'season_mode': 'normal'})
    click('player-next')
    s = wait(lambda s: s['episode'] == 3 and not s['mediaLoading'] and not s['mediaError'] and any(x['id'] == 'seasons' for x in s['playerControls']['content']))
    assert counts(s) == (before[0] + 1, before[1] + 1)
    assert s['focusedId'] == 'player-next' and button(s, 'episodes')['status'] == '3 / 80 集'
    checks.append('Series reappearance appends only its new button')
    click('player-previous')
    s = wait(lambda s: s['episode'] == 2 and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames'] > 5)
    assert s['focusedId'] == 'player-previous' and button(s, 'episodes')['status'] == '2 / 80 集'
    checks.append('Previous episode acts on current metadata and keeps its trigger focus')
    fixture({'season_mode': 'none'})
    click('player-seasons')
    wait(lambda s: s['modalDepth'] == 1)
    key(16777216)
    s = wait(lambda s: s['modalDepth'] == 0 and s['focusedId'] == 'player-seasons')
    act('seek', max(0, s['videoDuration'] - 700))
    s = wait(lambda s: s['episode'] == 3 and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames'] > 5)
    assert not any(x['id'] == 'seasons' for x in s['playerControls']['content'])
    assert s['focusedLayer'] == 'player' and any(n['id'] == s['focusedId'] for n in s['focusTargets'])
    checks.append('Automatic episode advance repairs focus when the selected optional button disappears')
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(dict(checks=checks, final=s), ensure_ascii=False, indent=2))
    print('PASS', len(checks), 'player button lifecycle checks', flush=True)
finally:
    fixture({'season_mode': original})
