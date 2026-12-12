"""Fixture-only brief-state/metrics isolation, Qt key dispatch and frame-stage records."""
import argparse
import json
import time
import urllib.parse
import urllib.request
from pathlib import Path
p=argparse.ArgumentParser(__doc__)
p.add_argument('--url',default='http://127.0.0.1:54213/')
p.add_argument('--output',type=Path,required=True)
p.add_argument('--require-render',action='store_true')
a=p.parse_args();checks=[];samples={}
def get(path='state',detail=False):
    with urllib.request.urlopen(a.url.rstrip('/')+'/'+path,timeout=12) as r:
        body=r.read();value=json.loads(body)
        return (value,len(body),dict(r.headers)) if detail else value

def act(name,value):
    return get('action?'+urllib.parse.urlencode(dict(name=name,value=str(value),brief='true')))
def wait(test):
    end=time.monotonic()+25
    while time.monotonic()<end:
        s=get('state?brief=true')
        if test(s):return s
        time.sleep(.06)
    raise AssertionError({k:s.get(k) for k in ['section','focusedId','loading','opened']})
s=wait(lambda s:s['ready'] and s['menuWarmComplete'])
assert str(s['playingId']).startswith('810000000000000'),'Explicit fixture required'
try:
    while get('state?brief=true')['opened'] or get('state?brief=true')['modalDepth']:
        act('key',16777216);time.sleep(.4)
    act('section','home');wait(lambda s:s['section']=='home' and not s['loading'])
    act('focus','home-card-0');wait(lambda s:s['focusedId']=='home-card-0')
    full,full_bytes,headers=get('state',True);brief,brief_bytes,brief_headers=get('state?brief=true',True)
    for k in ['section','opened','focusedId','ready']:assert brief[k]==full[k],k
    assert not any(k in brief for k in ['focusTargets','frame_spans_ms','gui_ticks_ms','performanceEvents','resident_kib'])
    assert brief_bytes<full_bytes/2,(brief_bytes,full_bytes)
    samples['payloads']={'full':full_bytes,'brief':brief_bytes,'full_collect_ms':full['probe_collect_ms'],'brief_collect_ms':brief['probe_collect_ms']}
    checks.append('Brief status agrees on stable state and omits geometry/frame snapshots')
    assert int(headers['X-Probe-Serialize-Us'])>=0 and int(brief_headers['X-Probe-Serialize-Us'])>=0
    checks.append('Collection and serialization timing are independently observable')
    m=get('metrics');assert 'frame_spans_ms' in m and 'input_events' in m and 'focusTargets' not in m
    checks.append('Frame metrics omit navigation geometry')
    result=get('key?code=16777236&brief=true');assert result['key_posted']
    wait(lambda s:s['focusedId']=='home-card-1')
    events=get('metrics')['input_events'];assert any(x['key']==16777236 and x['pressed'] for x in events) and any(x['key']==16777236 and not x['pressed'] for x in events)
    checks.append('Posted Qt press/release traverses the real QML key handlers')
    assert not get('key?code=16777274&brief=true')['key_posted']
    assert not any(x['key']==16777274 for x in get('metrics')['input_events'])
    checks.append('Unsupported key is rejected without dispatch')
    get('control?tracePerformance=true&brief=true');get('reset?brief=true');get('key?code=16777234&brief=true')
    wait(lambda s:s['focusedId']=='home-card-0');time.sleep(.7);m=get('metrics');samples['stages']=m['frame_spans_ms']
    complete=[x for x in m['frame_spans_ms'] if all(x.get(k,0)>0 for k in ['sync_begin','sync_end','render_begin','render_end'])]
    if a.require_render:assert complete,'No complete render-stage samples'
    for x in complete:assert x['begin']<=x['sync_begin']<=x['sync_end']<=x['render_begin']<=x['render_end']<=x['end'],x
    checks.append({'check':'Render stage timestamps ordered','complete_frames':len(complete),'render_required':a.require_render})
    print('PASS',len(checks),'probe calibration checks')
finally:
    a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps({'checks':checks,'samples':samples},indent=2))
