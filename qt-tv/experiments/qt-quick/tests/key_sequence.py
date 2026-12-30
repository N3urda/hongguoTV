"""Fixture-only directional replay: validation, dispatch, source stability and cancel."""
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


def get(path='state?brief=true'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=15))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value), brief='true')))


def wait(predicate):
    end = time.monotonic() + 30
    while time.monotonic() < end:
        s = get()
        if predicate(s):
            return s
        time.sleep(.06)
    raise AssertionError(s)


def replay(codes, interval=80):
    # urlencode escapes commas, exercising the URL decoding boundary.
    return get('keys?' + urllib.parse.urlencode(dict(codes=','.join(map(str, codes)), interval=interval, brief='true')))


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
get('keys?cancel=true&brief=true')
while get()['opened'] or get()['modalDepth']:
    get('key?code=16777216&brief=true')
    time.sleep(.4)
act('section', 'home')
act('focus', 'home-card-0')
s = wait(lambda s: s['focusedId'] == 'home-card-0' and s['playingId'] == '8100000000000000000' and not s['mediaLoading'] and not s['mediaError'])
generation = s['mediaGeneration']
revision = s['sequence_revision']
for codes, interval in [([], 80), ([16777221], 80), ([16777236] * 49, 80), ([16777236], 39), ([16777236], 1001)]:
    result = replay(codes, interval)
    assert not result['sequence_accepted'] and result['sequence_revision'] == revision
checks.append('Empty, non-directional, excessive and out-of-range requests dispatch nothing')
result = replay([16777236, 16777234] * 2)
assert result['sequence_accepted'] and result['sequence_revision'] == revision + 1
stamp = result['snapshot_ms']
time.sleep(.8)
s = wait(lambda s: not s['sequence_active'] and s['sequence_posted'] == 4)
assert s['focusedId'] == 'home-card-0' and s['mediaGeneration'] == generation
checks.append('Encoded directional sequence finishes on the expected card without changing media')
events = [e for e in get('metrics')['input_events'] if e['on_window'] and not e['pressed'] and e['at_ms'] >= stamp]
assert [e['key'] for e in events] == [16777236, 16777234] * 2
assert all(b['at_ms'] - a['at_ms'] >= 30 for a, b in zip(events, events[1:]))
checks.append('Each replayed key traverses the real window release handler with separated timing')
result = replay([16777236, 16777234] * 20)
assert result['sequence_accepted']
assert not replay([16777236])['sequence_accepted']
checks.append('Concurrent sequences are rejected')
cancelled = get('keys?cancel=true&brief=true')
time.sleep(.25)
s = get()
assert not s['sequence_active'] and s['sequence_posted'] == cancelled['sequence_posted'] < 40
checks.append('Cancellation stops future posts')
act('focus', 'home-card-0')
a.output.parent.mkdir(parents=True, exist_ok=True)
a.output.write_text(json.dumps(dict(checks=checks, events=events), indent=2))
print('PASS', len(checks), 'directional replay checks', flush=True)
