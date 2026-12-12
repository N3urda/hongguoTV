"""Fixture-only shared clock scope, quiescence and live reverse-transition checks."""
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


def get(path='state'):
    if not path.startswith('metrics'):
        path += ('&' if '?' in path else '?') + 'brief=true'
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value))))


def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        s = get()
        if test(s):
            return s
        time.sleep(.06)
    raise AssertionError({k: s.get(k) for k in ['section', 'opened', 'progress', 'sharedSpringScope', 'sharedSpringCount', 'focusedId']})


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = {k: s[k] for k in ['sharedSprings', 'animations']}
try:
    while get()['opened'] or get()['modalDepth']:
        get('key?code=16777216')
        time.sleep(.4)
    get('control?sharedSprings=true')
    act('animations', 'true')
    act('section', 'home')
    wait(lambda s: s['section'] == 'home' and not s['loading'] and s['sharedSpringScope'])
    act('focus', 'home-card-0')
    wait(lambda s: s['sharedSpringCount'] == 0 and not s['sharedSpringTicking'])
    checks.append('Settled home uses no shared animation ticks')
    get('key?code=16777236')
    wait(lambda s: s['focusedId'] == 'home-card-1')
    act('animations', 'false')
    wait(lambda s: not s['sharedSpringTicking'] and s['sharedSpringCount'] == 0)
    checks.append('Disabling animations cancels all shared registrations')
    act('animations', 'true')
    act('section', 'latest')
    wait(lambda s: s['section'] == 'latest' and not s['loading'] and s['focusedId'] == 'catalog-card-0')
    assert not get()['sharedSpringScope']
    checks.append('Catalog navigation retains individual animation scheduling')
    get('key?code=16777221&brief=true')
    wait(lambda s: s['opened'] and s['progress'] > .05 and s['sharedSpringScope'])
    # Keep the transport and its large frame history out of the live reversal.
    # The probe posts ordinary Qt Back press/releases, not a direct leave call.
    posted = get('key?code=16777216&back_pair=true')['key_posted_at_ms']
    wait(lambda s: not s['opened'] and s['progress'] == 0 and s['focusedId'] == 'catalog-card-0' and not s['sharedSpringScope'])
    actual = [e for e in get('metrics')['input_events'] if e['on_window'] and e['pressed']
              and e['key'] == 16777216 and e['at_ms'] >= posted]
    assert len(actual) == 2, actual
    assert actual[1]['at_ms'] - actual[0]['at_ms'] >= 150, actual
    assert actual[0]['opened'] and actual[0]['controlsVisible'], actual
    assert actual[1]['opened'] and not actual[1]['controlsVisible'], actual
    assert .001 < actual[1]['progress'] < 1, actual
    wait(lambda s: s['sharedSpringCount'] == 0 and not s['sharedSpringTicking'])
    checks.append('Live playback reversal restores the catalog source and drains the clock')
    act('section', 'home')
    wait(lambda s: s['sharedSpringScope'] and not s['loading'])
    act('focus', 'home-card-0')
    get('key?code=16777236')
    get('control?sharedSprings=false')
    assert not get()['sharedSpringScope']
    get('control?sharedSprings=true')
    wait(lambda s: s['sharedSpringScope'] and s['focusedId'] == 'home-card-1' and s['sharedSpringCount'] == 0)
    checks.append('Switching drivers during focus preserves the selected card and settles')
    print('PASS', len(checks), 'shared spring path checks')
finally:
    get('control?sharedSprings=' + str(original['sharedSprings']).lower())
    act('animations', str(original['animations']).lower())
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
