"""Sidebar page entry and cancellation while QML controls incubate; fixture only.

Uses an explicitly running opt-in probe, never installs or launches devices.
Checks automatic entry separately from tests that explicitly focus a control.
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
get('control?asynchronousPages=true')
expected = {'settings': 'settings-sidebarExpanded-0', 'home': 'home-card-0',
            'browse': 'search-input', 'rank': 'catalog-card-0', 'latest': 'catalog-card-0',
            'history': 'catalog-card-0', 'favorites': 'catalog-card-0',
            'follows': 'catalog-card-0', 'account': 'account-qr'}
try:
    for section, target in expected.items():
        select(section)
        wait(lambda s: s['section'] == section and not s['loading']
             and s['focusedLayer'] == 'page' and s['focusedId'] == target)
        checks.append('Automatic entry: ' + section)
    # The request can still be incubating; a newer explicit sidebar focus wins.
    select('settings')
    act('focus', 'side-home')
    time.sleep(1)
    assert get()['focusedId'] == 'side-home' and get()['focusedLayer'] == 'sidebar'
    checks.append('Sidebar focus cancels a late page entry')
    # Back during entry must remain on the sidebar after queued creation finishes.
    select('rank')
    key(16777216)
    time.sleep(1)
    assert get()['focusedId'] == 'side-rank' and get()['focusedLayer'] == 'sidebar'
    checks.append('Back cancels a late page entry')
    for section in ['latest', 'browse', 'settings', 'home']:
        select(section)
    wait(lambda s: s['section'] == 'home' and s['focusedId'] == 'home-card-0')
    time.sleep(.5)
    assert get()['section'] == 'home' and get()['focusedId'] == 'home-card-0'
    checks.append('Rapid section changes settle on the final page and target')
    print('PASS', len(checks), 'automatic page-entry and cancellation checks', flush=True)
finally:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
