"""Visited header reuse, natural layout, hidden navigation and lifetime; fixture only."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path
p=argparse.ArgumentParser(__doc__)
p.add_argument('--url',default='http://127.0.0.1:54213/')
p.add_argument('--output',type=Path,required=True)
a=p.parse_args();checks=[]
def get(path='state'):
    return json.load(urllib.request.urlopen(a.url.rstrip('/')+'/'+path,timeout=12))
def act(name,value):
    return get('action?'+urllib.parse.urlencode(dict(name=name,value=str(value))))
def wait(test):
    end=time.monotonic()+25
    while time.monotonic()<end:
        s=get()
        if test(s):return s
        time.sleep(.06)
    raise AssertionError({k:s.get(k) for k in ['section','focusedId','loading','catalogHeaderCreates']})
def section(name,focus):
    act('section',name)
    return wait(lambda s:s['section']==name and not s['loading'] and s['focusedId']==focus)
s=wait(lambda s:s['ready'] and s['menuWarmComplete'])
assert str(s['playingId']).startswith('810000000000000'),'Explicit fixture required'
original={k:s[k] for k in ['retainCatalogHeaders','lazyCatalogHeaders']}
try:
    while get()['opened'] or get()['modalDepth']:
        act('key',16777216);time.sleep(.4)
    get('control?retainCatalogHeaders=true&lazyCatalogHeaders=true&tracePerformance=true')
    section('settings','settings-sidebarExpanded-0')
    s=section('latest','catalog-card-0');before=s['catalogHeaderCreates']
    s=section('browse','search-input');assert s['catalogHeaderCreates']==before+1
    checks.append('First search visit creates only its own header group')
    before=s['catalogHeaderCreates'];s=section('latest','catalog-card-0')
    assert s['catalogHeaderCreates']==before
    t={n['id']:n for n in s['focusTargets']}
    assert t['catalog-card-0']['y']>t['new-gender-0']['y']+150
    checks.append('Returning to latest reuses the header and preserves its height')
    s=section('browse','search-input');assert s['catalogHeaderCreates']==before
    assert not any(n['id'].startswith(('new-view-','new-gender-')) for n in s['focusTargets'])
    checks.append('Hidden retained latest controls are excluded from navigation')
    s=section('rank','catalog-card-0');before=s['catalogHeaderCreates']
    section('latest','catalog-card-0');s=section('rank','catalog-card-0')
    assert s['catalogHeaderCreates']==before
    act('focus','rank-filter');act('key',16777221)
    wait(lambda s:s['focusedId']=='rank-panel-0-0')
    checks.append('Retained ranking header still opens and focuses filter options')
    section('settings','settings-sidebarExpanded-0');before=get()['catalogHeaderCreates']
    s=section('latest','catalog-card-0');assert s['catalogHeaderCreates']==before+1
    checks.append('Leaving Catalog destroys its cache; cold entry creates just one group')
    s=section('browse','search-input')
    if s['searchQuery']:
        act('focus','clear-search');act('key',16777221)
        wait(lambda s:not s['loading'] and not s['searchQuery'])
    act('focus','guess-0');act('key',16777221)
    wait(lambda s:not s['loading'] and s['searchQuery']=='长生')
    section('latest','catalog-card-0')
    act('search','重生');wait(lambda s:s['section']=='browse' and not s['loading'])
    act('focus','search-submit');act('key',16777221)
    wait(lambda s:not s['loading'])
    assert get()['searchQuery']=='重生', 'Cached input resubmitted an obsolete keyword'
    checks.append('Cached keyword input rebinds to the current committed query')
    print('PASS',len(checks),'header cache checks')
finally:
    get('control?'+urllib.parse.urlencode({k:str(v).lower() for k,v in original.items()}))
    a.output.parent.mkdir(parents=True,exist_ok=True)
    a.output.write_text(json.dumps(checks,ensure_ascii=False,indent=2))
