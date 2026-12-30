"""Fixture-only snapshots must not compute media statistics on the frame path."""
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
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))


def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=str(value), brief='true')))


s = get()
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
while get()['modalDepth'] or get()['opened']:
    get('key?code=16777216&brief=true')
    time.sleep(.4)
act('section', 'home')
act('focus', 'home-card-0')
end = time.monotonic() + 25
while time.monotonic() < end:
    s = get()
    if s['section'] == 'home' and s['playingId'] == '8100000000000000000' and s['focusedId'] == 'home-card-0' and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames'] > 8:
        break
    time.sleep(.06)
else:
    raise AssertionError('Fixture playback did not become ready')
time.sleep(.8)
before = get()
time.sleep(1.2)
after = get()
assert after['mediaGeneration'] == before['mediaGeneration']
assert after['decodedFrames'] - before['decodedFrames'] >= 8
assert after['media_statistics_reads'] == before['media_statistics_reads']
checks.append('Live decoded frames do not cause statistics getter calls')
metrics = get('metrics')
assert metrics['media_statistics_reads'] == after['media_statistics_reads'] + 1
stats = metrics['mediaStatistics']
assert stats['source_revision'] == stats['native_revision'] > 0
assert stats['source_delivered'] > 0 and stats['source_produced'] > 0
checks.append('Metrics fetch one current native statistics snapshot')
full = get('state')
assert full['media_statistics_reads'] == metrics['media_statistics_reads'] + 1
assert full['mediaStatistics']['source_revision'] == stats['source_revision']
checks.append('Full state preserves the existing statistics payload')
reset = get('reset?brief=true')
assert reset['media_statistics_reads'] == full['media_statistics_reads']
checks.append('Brief polling and frame reset do not read statistics')
for k in ['opened', 'section', 'focusedId', 'modalDepth']:
    assert reset[k] == before[k]
checks.append('Snapshots preserve the active interaction scope')
a.output.parent.mkdir(parents=True, exist_ok=True)
a.output.write_text(json.dumps({'checks': checks, 'before': before, 'after': after, 'metrics': metrics}, indent=2))
print('PASS', len(checks), 'on-demand statistics checks')
