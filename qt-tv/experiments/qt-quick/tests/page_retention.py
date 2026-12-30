"""Retained Home identities, hidden focus isolation and Settings scroll reset.

Runs against an explicitly started fixture/probe; never installs or launches.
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


def wait(predicate):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        state = get()
        if predicate(state):
            return state
        time.sleep(.08)
    raise AssertionError({k: state.get(k) for k in ['section', 'focusedId', 'loading', 'pageOffset']})


def select(section, target):
    act('focus', 'side-' + section)
    wait(lambda s: s['focusedId'] == 'side-' + section)
    act('key', 16777221)
    return wait(lambda s: s['section'] == section and not s['loading'] and s['focusedId'] == target)


assert str(get()['playingId']).startswith('810000000000000'), 'Explicit fixture required'
get('control?retainCorePages=true')
try:
    initial = select('home', 'home-card-0')
    created = initial['homeDelegatesCreated']
    removed = initial['homeDelegatesRemoved']
    for section, target in [('settings', 'settings-sidebarExpanded-0'), ('rank', 'catalog-card-0')]:
        state = select(section, target)
        assert state['homeDelegatesCreated'] == created
        assert state['homeDelegatesRemoved'] == removed
        assert not any(n['id'].startswith('home-card-') for n in state['focusTargets'])
        checks.append('Hidden Home retains objects without focus candidates: ' + section)
    state = select('home', 'home-card-0')
    assert state['homeDelegatesCreated'] == created and state['homeDelegatesRemoved'] == removed
    checks.append('Return to cached Home preserves Poster identities')
    select('settings', 'settings-sidebarExpanded-0')
    # Move through actual focus targets until the viewport has scrolled.
    for _ in range(24):
        act('key', 16777237)
        if get()['pageOffset'] > 100:
            break
    assert get()['pageOffset'] > 100
    select('home', 'home-card-0')
    state = select('settings', 'settings-sidebarExpanded-0')
    assert state['pageOffset'] == 0
    checks.append('Reused Settings resets scroll and enters its first option')
    select('home', 'home-card-0')
    print('PASS', len(checks), 'page retention checks', flush=True)
finally:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
