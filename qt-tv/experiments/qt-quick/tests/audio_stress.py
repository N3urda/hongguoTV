"""Sustained PCM delivery while menus animate; explicit fixture and opt-in probe only.

Does not install, launch, or select a device. Software-emulator success is a
queue/lifecycle check, not audio listening or a television performance result.
"""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

p = argparse.ArgumentParser(__doc__)
p.add_argument('--url', default='http://127.0.0.1:54213/')
p.add_argument('--seconds', type=int, default=30)
p.add_argument('--output', type=Path, required=True)
a = p.parse_args()
rows = []


def get(path='state'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=8))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))


def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        s = get()
        if test(s):
            return s
        time.sleep(.15)
    raise AssertionError('State wait expired: ' + str(s.get('dialogueError')))


def key(code):
    act('key', code)
    time.sleep(.2)


def click(target):
    act('focus', target)
    wait(lambda s: s['focusedId'] == target)
    key(16777221)


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
assert a.seconds >= 10, 'Use a sustained window'
try:
    while get()['modalDepth'] or get()['opened']:
        key(16777216)
    wait(lambda s: s['progress'] == 0)
    act('section', 'home')
    click('home-card-0')
    wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading'])
    act('mode', 1)
    act('animations', 'true')
    act('audioMix', 100)
    before = wait(lambda s: s['dialogueActive'] and s['audioStatistics'].get('blocks', 0) > 3)
    start = time.monotonic()
    while time.monotonic() - start < a.seconds:
        get('control?controlsVisible=true')
        click('player-quality')
        wait(lambda s: s['modalDepth'] == 1)
        time.sleep(.35)
        key(16777216)
        wait(lambda s: s['modalDepth'] == 0)
        s = get()
        rows.append({k: s[k] for k in ['videoPosition', 'decodedFrames', 'dialogueActive',
                                     'dialogueError', 'mediaStatistics', 'audioStatistics',
                                     'window_active', 'inactive_transitions']})
        assert s['window_active'] and s['inactive_transitions'] == before['inactive_transitions'], 'Foreground changed'
        assert s['dialogueActive'] and not s['dialogueError'], rows[-1]
        assert s['mediaStatistics']['processed_audio'] and s['mediaStatistics']['native_muted'], rows[-1]
        assert s['mediaStatistics']['audio_overflows'] == before['mediaStatistics']['audio_overflows'], rows[-1]
    assert s['videoPosition'] > before['videoPosition'] and s['decodedFrames'] > before['decodedFrames']
    print('PASS sustained processed audio and animated menus', len(rows), 'cycles', flush=True)
finally:
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(rows, ensure_ascii=False, indent=2))
    act('audioMix', 0)
