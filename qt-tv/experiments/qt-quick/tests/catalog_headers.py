"""Fixture-only hidden search controls, page re-entry and search navigation."""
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
    return json.load(urllib.request.urlopen(a.url.rstrip('/') + '/' + path, timeout=12))

def act(name, value):
    return get('action?' + urllib.parse.urlencode(dict(name=name, value=value)))

def wait(test):
    end = time.monotonic() + 25
    while time.monotonic() < end:
        s = get()
        if test(s):
            return s
        time.sleep(.06)
    raise AssertionError({k: s.get(k) for k in ['section', 'focusedId', 'loading', 'modalDepth']})

def section(name, focus):
    act('section', name)
    return wait(lambda s: s['section'] == name and not s['loading'] and s['focusedId'] == focus)

s = wait(lambda s:s['ready'] and s['menuWarmComplete'])
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
original = s['lazyCatalogHeaders']
original_async = s['asynchronousCatalog']
original_retain = s['retainCatalogHeaders']
try:
    while get()['opened'] or get()['modalDepth']:
        act('key', 16777216)
        time.sleep(.4)
    for enabled in [False, True]:
        get('control?asynchronousCatalog=' + str(enabled).lower())
        section('settings', 'settings-sidebarExpanded-0')
        section('latest', 'catalog-card-0')
        wait(lambda s: s['catalogResidents'] >= 18)
        checks.append({'check': 'Catalog commits existing data after loader completion', 'asynchronous': enabled})
    get('control?asynchronousCatalog=false&retainCatalogHeaders=false')
    section('browse', 'search-input')
    s = section('latest', 'catalog-card-0')
    targets = {n['id']:n for n in s['focusTargets']}
    assert targets['catalog-card-0']['y'] > targets['new-gender-0']['y'] + 150, targets
    checks.append({'check':'Latest header occupies space above the first card'})
    get('control?lazyCatalogHeaders=false')
    time.sleep(.4)
    eager = get()['registeredNavigationNodes']
    get('control?lazyCatalogHeaders=true')
    time.sleep(.4)
    lazy = get()['registeredNavigationNodes']
    assert eager > lazy, (eager, lazy)
    checks.append({'check': 'Hidden search controls absent', 'eager_nodes': eager, 'lazy_nodes': lazy})
    for name in ['rank', 'latest', 'favorites']:
        section(name, 'catalog-card-0')
        section('browse', 'search-input')
        checks.append({'check': 'Search re-entry after ' + name})
    act('search', '重生')
    wait(lambda s: s['section'] == 'browse' and not s['loading'] and any(n['id'] == 'search-submit' for n in s['focusTargets']))
    act('focus', 'search-input')
    act('key', 16777237)
    wait(lambda s: s['focusedId'] == 'search-submit')
    checks.append({'check': 'Down from search reaches submit without suggestions'})
    act('focus', 'clear-search')
    act('key', 16777221)
    wait(lambda s: not s['loading'] and any(n['id'] == 'browse-filter' for n in s['focusTargets']))
    checks.append({'check': 'Clear search restores discovery actions'})
    print('PASS', len(checks), 'search header checks')
finally:
    get('control?lazyCatalogHeaders=' + str(original).lower() + '&asynchronousCatalog=' + str(original_async).lower() + '&retainCatalogHeaders=' + str(original_retain).lower())
    a.output.parent.mkdir(parents=True, exist_ok=True)
    a.output.write_text(json.dumps(checks, ensure_ascii=False, indent=2))
