"""Menu residency and cold-input regression; requires the explicit tests/fixture.py service."""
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
    return json.load(urllib.request.urlopen(args.url.rstrip('/') + '/' + path, timeout=8))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=value)))


def wait(predicate):
    for _ in range(160):
        state = get()
        if predicate(state):
            return state
        time.sleep(.06)
    raise AssertionError({key: state.get(key) for key in ['focusedId', 'modalTitle', 'modalDepth', 'mediaError']})


def key(code):
    act('key', code)
    time.sleep(.18)  # Respect the remote's existing Back debounce.


def click(target):
    # A newly selected page may still be incubating its target control.
    wait(lambda state: act('focus', target)['focusedId'] == target)
    key(16777221)


try:
    state = wait(lambda s: s['ready'])
    assert str(state['playingId']).startswith('810000000000000'), 'Use the explicit fixture, not a real account'
    while get()['modalDepth']:
        key(16777216)
    while get()['opened']:
        key(16777216)
    wait(lambda s: s['progress'] == 0)
    act('section', 'account')
    click('account-phone')
    wait(lambda s: s['modalTitle'] == '手机号' and s['focusedId'].endswith('-input'))
    checks.append('Lazy phone input owns modal focus')
    key(16777216)
    wait(lambda s: s['modalDepth'] == 0 and s['focusedId'] == 'account-phone')
    checks.append('Lazy input Back restores trigger')
    act('section', 'home')
    click('home-card-0')
    wait(lambda s: s['opened'] and s['progress'] == 1)
    get('control?controlsVisible=true')
    click('player-interactions')
    wait(lambda s: s['modalTitle'] == '互动' and s['focusedLayer'] == 'modal-1')
    click('modal-1-option-1')
    wait(lambda s: s['modalTitle'] == '发弹幕' and s['focusedId'].endswith('-input'))
    checks.append('Reused interaction menu opens cold text input')
    key(16777216)
    wait(lambda s: s['modalDepth'] == 0 and s['opened'])
    get('control?controlsVisible=true')
    click('player-interactions')
    click('modal-1-option-4')
    wait(lambda s: s['modalTitle'] == '评论' and s['modalDepth'] == 1)
    wait(lambda s: any(n['id'] == 'modal-1-comment-reply-0' for n in s['focusTargets']))
    click('modal-1-comment-reply-0')
    wait(lambda s: s['modalTitle'] == '回复' and s['modalDepth'] == 2)
    key(16777216)
    wait(lambda s: s['modalTitle'] == '评论' and s['focusedId'] == 'modal-1-comment-reply-0')
    checks.append('Nested cold reply restores the retained parent scope')
    click('modal-1-compose')
    wait(lambda s: s['modalTitle'] == '发表评论' and s['focusedId'].endswith('-input'))
    key(16777216)
    wait(lambda s: s['modalTitle'] == '评论' and s['focusedId'] == 'modal-1-compose')
    key(16777216)
    wait(lambda s: s['modalDepth'] == 0 and s['opened'])
    checks.append('Cold compose Back restores comment and then player')
    get('control?controlsVisible=true')
    click('player-episodes')
    current = get()['episode'] - 1
    wait(lambda s: s['focusedId'] == 'modal-1-option-' + str(current))
    # Scroll the logical grid faster than typical remote repeats, including
    # across delegates being pooled/recreated and springs still in flight.
    def grid_key(code, target):
        act('key', code)
        time.sleep(.03)
        wait(lambda s: s['focusedId'] == 'modal-1-option-' + str(target))
    while current >= 4:
        current -= 4
        grid_key(16777235, current)
    while current > 0:
        current -= 1
        grid_key(16777234, current)
    for row in range(1, 18):
        grid_key(16777237, row * 4)
    grid_key(16777236, 69)
    key(16777221)
    wait(lambda s: s['episode'] == 70 and s['modalDepth'] == 0)
    checks.append('Virtual episode grid reaches and selects episode 70')
    get('control?controlsVisible=true')
    click('player-episodes')
    wait(lambda s: s['focusedId'] == 'modal-1-option-69')
    checks.append('Reopened grid focuses the selected episode')
    for row in range(16, -1, -1):
        grid_key(16777235, row * 4 + 1)
    key(16777235)
    wait(lambda s: s['focusedId'] == 'modal-1-close')
    key(16777216)
    wait(lambda s: s['modalDepth'] == 0 and s['focusedId'] == 'player-episodes')
    checks.append('Rapid upward recycling preserves focus and exits the first row')
    print('PASS', len(checks), 'menu and virtual-grid checks', flush=True)
finally:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
