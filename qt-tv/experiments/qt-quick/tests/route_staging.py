"""Route construction regression on an explicitly running fixture probe."""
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
assert not state['opened'] and not state['modalDepth'], 'Start on a catalog page'
original = state['stageCatalogRoute']
try:
    get('control?stageCatalogRoute=true&asynchronousCatalog=false')
    for source, target in [('rank', 'latest'), ('latest', 'rank'), ('rank', 'latest')]:
        select(source)
        wait(lambda s: s['section'] == source and not s['loading'] and s['focusedId'] == 'catalog-card-0')
        before = get()['catalogCreates']
        select(target)
        state = wait(lambda s: s['section'] == target and not s['loading'] and s['focusedId'] == 'catalog-card-0')
        created = state['catalogCreates'] - before
        assert 0 < created <= state['itemCount'], (source, target, created, state['itemCount'])
        checks.append(dict(source=source, target=target, created=created, results=state['itemCount']))
    # Compare the settled visual result of both orders, not two video frames.
    import base64
    for staged in [False, True]:
        get('control?stageCatalogRoute=' + str(staged).lower())
        select('rank')
        wait(lambda s: s['section'] == 'rank' and not s['loading'] and s['focusedId'] == 'catalog-card-0')
        select('latest')
        wait(lambda s: s['section'] == 'latest' and not s['loading'] and s['focusedId'] == 'catalog-card-0')
        time.sleep(1.5)
        image = get('screenshot?full=true')
        args.output.parent.mkdir(parents=True, exist_ok=True)
        (args.output.parent / ('latest-staged-' + str(staged) + '.png')).write_bytes(base64.b64decode(image['png']))
    print('PASS', len(checks), 'route construction checks', flush=True)
finally:
    get('control?stageCatalogRoute=' + str(original).lower())
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
