"""Fixture-only catalog layer retention, release and cancellation regression.

Requires an already running, explicitly enabled probe; never installs devices.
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
parser.add_argument('--fixture', help='Optional explicit fixture URL to hold a request while navigating away')
args = parser.parse_args()
checks = []


def get(path='state', brief=True):
    if brief:
        path += ('&' if '?' in path else '?') + 'brief=true'
    return json.load(urllib.request.urlopen(args.url.rstrip('/') + '/' + path, timeout=15))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))


def key(code):
    return get('key?code=' + str(code))


def wait(test):
    end = time.monotonic() + 30
    while time.monotonic() < end:
        state = get()
        if test(state):
            return state
        time.sleep(.05)
    raise AssertionError({k: state.get(k) for k in ['section', 'focusedId', 'loading', 'modalDepth', 'opened']})


def loaded(section):
    return wait(lambda s: s['section'] == section and not s['loading']
                and s['focusedId'] == ('search-input' if section == 'browse' else 'catalog-card-0'))


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = get(brief=False)['pinGridLayers']
fixture_state = None
if args.fixture:
    fixture_state = json.load(urllib.request.urlopen(args.fixture.rstrip('/') + '/__test/state', timeout=10))['data']


def fixture_control(**values):
    request = urllib.request.Request(args.fixture.rstrip('/') + '/__test/control',
        data=json.dumps(values).encode(), headers={'Content-Type': 'application/json'})
    json.load(urllib.request.urlopen(request, timeout=10))
try:
    while get()['opened'] or get()['modalDepth']:
        key(16777216)
        time.sleep(.4)
    act('section', 'latest')
    loaded('latest')
    for enabled in [False, True]:
        get('control?pinGridLayers=' + str(enabled).lower())
        for section in ['browse', 'latest', 'favorites', 'latest']:
            before = get()['catalogLayerPins']
            act('focus', 'side-' + section)
            key(16777221)
            after = loaded(section)
            assert (after['catalogLayerPins'] > before) == enabled
            assert get(brief=False)['catalog_held_layers'] == 0
            checks.append(('Retained' if enabled else 'Ordinary') + ' layers release after ' + section)
    if args.fixture:
        fixture_control(list_delay=1.5)
    pending = act('search', 'fixture-cancel-pins-' + str(time.time_ns()))
    assert pending['loading'], 'Expected a new asynchronous query'
    if args.fixture:
        assert get(brief=False)['catalog_held_layers'] > 0, 'No layer retained during the held request'
    act('section', 'settings')
    wait(lambda s: s['section'] == 'settings' and s['focusedId'] == 'settings-sidebarExpanded-0')
    if args.fixture:
        time.sleep(1.8)
        fixture_control(list_delay=fixture_state['list_delay'])
    assert get(brief=False)['catalog_held_layers'] == 0
    checks.append('Leaving after query start releases held layers' + (' with a forced pending request' if args.fixture else ''))
    if args.fixture:
        fixture_control(fail_list=True)
        act('search', 'fixture-failed-pins-' + str(time.time_ns()))
        wait(lambda s: s['section'] == 'browse' and not s['loading'])
        failed = get(brief=False)
        assert failed['catalogError'] and failed['itemCount'] == 0
        assert failed['catalog_held_layers'] == 0
        fixture_control(fail_list=fixture_state['fail_list'])
        checks.append('Failed request clears retained layers and old results')
    for section in ['latest', 'browse', 'favorites', 'latest']:
        act('section', section)
    loaded('latest')
    assert get(brief=False)['catalog_held_layers'] == 0
    checks.append('Rapid route replacement leaves no held layers')
    key(16777221)
    wait(lambda s: s['opened'] and s['progress'] == 1 and not s['mediaLoading'] and not s['mediaError'])
    for _ in range(4):
        if not get()['opened']:
            break
        key(16777216)
        time.sleep(.35)
    wait(lambda s: not s['opened'] and s['progress'] == 0 and s['focusedId'] == 'catalog-card-0')
    assert get(brief=False)['catalog_held_layers'] == 0
    checks.append('Playback return restores the original card without a held layer')
    print('PASS', len(checks), 'pinned layer lifecycle checks', flush=True)
finally:
    if fixture_state is not None:
        fixture_control(list_delay=fixture_state['list_delay'], fail_list=fixture_state['fail_list'])
    get('control?pinGridLayers=' + str(original).lower())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
