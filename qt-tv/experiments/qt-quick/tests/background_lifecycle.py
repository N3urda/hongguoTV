"""Fixture-only paused-frame refresh, seek alignment and idle capture suspension."""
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
    raise AssertionError({k: s.get(k) for k in ['section', 'opened', 'playbackState', 'decodedFrames', 'lastBackdropFrame', 'mediaLoading', 'mediaError']})


def click(target):
    act('focus', target)
    wait(lambda s: s['focusedId'] == target)
    key(16777221)


def close():
    for _ in range(8):
        s = get(brief=True)
        if not s['opened'] and not s['modalDepth'] and s['progress'] == 0:
            return
        key(16777216)
        time.sleep(.4)
    raise AssertionError('Could not leave playback')


def set_blur(enabled):
    close()
    act('section', 'settings')
    wait(lambda s: s['section'] == 'settings' and not s['loading'])
    click('settings-portraitBlur-' + str(int(enabled)))


def open_portrait():
    act('section', 'latest')
    wait(lambda s: s['section'] == 'latest' and not s['loading'])
    click('catalog-card-1')
    return wait(lambda s: s['opened'] and s['progress'] == 1 and s['playingId'] == '8100000000000000001'
                and s['decodedFrames'] > 8 and not s['mediaLoading'] and not s['mediaError'])


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = {k: s[k] for k in ['refreshPausedBackdrop']}
close()
# Observe the existing setting on an actual, fully opened portrait video.
original_blur = open_portrait()['dynamicBackdropActive']
set_blur(True)
try:
    get('control?tracePerformance=true&refreshPausedBackdrop=true', True)
    open_portrait()
    wait(lambda s: s['dynamicBackdropActive'])
    click('player-center')
    wait(lambda s: s['playbackState'] == 2)
    time.sleep(.4)
    before = get()
    get('control?refreshPausedBackdrop=false', True)
    act('seek', 5000)
    stale = wait(lambda s: s['playbackState'] == 2 and 4900 <= s['videoPosition'] <= 5100 and s['decodedFrames'] > before['decodedFrames'])
    time.sleep(.3)
    stale = get()
    assert stale['lastBackdropFrame'] < stale['decodedFrames']
    checks.append('Negative control reproduces a stale blurred frame after paused seek')
    get('control?refreshPausedBackdrop=true', True)
    s = wait(lambda s: s['playbackState'] == 2 and s['lastBackdropFrame'] == s['decodedFrames'] and s['lastBackdropGeneration'] == s['mediaGeneration'])
    assert s['videoBackdropCaptures'] > stale['videoBackdropCaptures']
    checks.append('Enabling paused refresh captures the current frame without resuming playback')
    for position in [8000, 12000]:
        before = get()
        act('seek', position)
        s = wait(lambda s: s['playbackState'] == 2 and abs(s['videoPosition'] - position) < 150
            and s['decodedFrames'] > before['decodedFrames'] and s['lastBackdropFrame'] == s['decodedFrames'])
        assert 0 < s['videoBackdropCaptures'] - before['videoBackdropCaptures'] <= s['decodedFrames'] - before['decodedFrames']
    checks.append('Repeated paused seeks refresh only newly delivered frames')
    time.sleep(.3)
    before = get()
    time.sleep(.7)
    s = get()
    assert s['decodedFrames'] == before['decodedFrames'] and s['videoBackdropCaptures'] == before['videoBackdropCaptures']
    checks.append('No new paused frames means no continuing background captures')
    get('control?controlsVisible=true', True)
    click('player-center')
    wait(lambda s: s['playbackState'] == 1)
    before = get()
    time.sleep(.7)
    s = get()
    assert s['videoBackdropCaptures'] > before['videoBackdropCaptures'] and s['decodedFrames'] > before['decodedFrames']
    checks.append('Resume restores the original dynamic sampling path')
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(dict(checks=checks, stale=stale, final=s), ensure_ascii=False, indent=2))
    print('PASS', len(checks), 'background lifecycle checks', flush=True)
finally:
    get('control?refreshPausedBackdrop=' + str(original['refreshPausedBackdrop']).lower(), True)
    set_blur(original_blur)
    close()
