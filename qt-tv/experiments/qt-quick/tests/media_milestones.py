"""Per-source media milestones across seek, supersession, failure and recovery.

Uses an explicitly running opt-in probe, never installs or launches devices.
Checks native frame production separately from GUI delivery and error recovery.
"""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path

parser = argparse.ArgumentParser(__doc__)
parser.add_argument('--url', default='http://127.0.0.1:54213/')
parser.add_argument('--fixture', default='http://127.0.0.1:54212/')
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


def fixture(values=None):
    url = args.fixture.rstrip('/') + '/__test/' + ('control' if values is not None else 'state')
    req = urllib.request.Request(url, json.dumps(values).encode(), {'Content-Type': 'application/json'}) if values is not None else url
    return json.load(urllib.request.urlopen(req, timeout=8))['data']

state = get()
assert str(state['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = fixture()
flags = {k: original[k] for k in ['fail_range', 'fail_full', 'audio_only', 'fail_play']}
snapshots = []
try:
    state = wait(lambda s: s['mediaStatistics']['source_delivered'] > 5 and s['mediaStatistics']['source_revision'] == s['mediaStatistics']['native_revision'] and not s['mediaError'])
    revision = state['mediaStatistics']['source_revision']
    events = state['mediaStatistics']['events']
    assert any(e['stage']=='first-produced' and e['revision']==revision for e in events)
    assert any(e['stage']=='first-delivered' and e['revision']==revision for e in events)
    checks.append('Current stream has native production and GUI delivery milestones')
    act('seek', 5000)
    state = wait(lambda s: 4500 <= s['videoPosition'] <= 8500 and any(e['stage']=='seek' and e['revision']==revision and e['position_ms']==5000 for e in s['mediaStatistics']['events']))
    snapshots.append(state['mediaStatistics'])
    checks.append('Seek is attributed to the current native stream')
    for index in [1,0,1,0,1]:
        act('focus', 'home-card-' + str(index))
        time.sleep(.05)
    state = wait(lambda s: s['playingId']=='8100000000000000001' and not s['mediaLoading'] and not s['mediaError'] and s['mediaStatistics']['source_delivered']>5 and s['mediaStatistics']['source_revision']==s['mediaStatistics']['native_revision'])
    snapshots.append(state['mediaStatistics'])
    checks.append('Rapid card selection delivers the final stream')
    fixture(dict(fail_range=True, fail_full=True, audio_only=False, fail_play=False))
    act('resetPlayback', '')
    act('focus', 'home-card-0')
    state = wait(lambda s: bool(s['mediaError']))
    stats = state['mediaStatistics']
    assert any(e['stage']=='error' and e['revision']==stats['source_revision'] for e in stats['events'])
    snapshots.append(stats)
    checks.append('Native media failure has stream-specific error context')
    fixture(dict(fail_range=False, fail_full=False, audio_only=False, fail_play=False))
    act('resetPlayback', '')
    act('focus', 'home-card-0')
    state = wait(lambda s: not s['mediaError'] and not s['mediaLoading'] and s['mediaStatistics']['source_delivered']>5 and s['mediaStatistics']['source_revision']==s['mediaStatistics']['native_revision'])
    stats = state['mediaStatistics']
    assert any(e['stage']=='first-delivered' and e['revision']==stats['source_revision'] for e in stats['events'])
    snapshots.append(stats)
    checks.append('Failure recovery has fresh frame milestones rather than cumulative counts')
    print('PASS', len(checks), 'media milestone checks', flush=True)
finally:
    fixture(flags)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(dict(checks=checks, snapshots=snapshots), indent=2))
