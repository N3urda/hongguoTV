"""Fixture-only native query lifecycle. Unsupported is explicit, never zero cost.

No device discovery/install. Use an already running owned probe. Positive GPU
measurement requires --require-active; otherwise unsupported drivers exercise
only safe opt-out/reset behavior and cannot validate native measurement cost.
"""
import argparse,json,time,urllib.request,urllib.parse
from pathlib import Path
p=argparse.ArgumentParser(__doc__);p.add_argument('--url',default='http://127.0.0.1:54213/');p.add_argument('--output',type=Path,required=True);p.add_argument('--require-active',action='store_true');a=p.parse_args();evidence={}
def g(path):return json.load(urllib.request.urlopen(a.url.rstrip('/')+'/'+path,timeout=15))
def wait(test):
 end=time.monotonic()+20
 while time.monotonic()<end:
  s=g('metrics')
  if test(s):return s
  time.sleep(.1)
 raise AssertionError({k:s.get(k) for k in ['gpu_timer','focusedId','frames']})
def act(name,value):return g('action?'+urllib.parse.urlencode(dict(name=name,value=value,brief='true')))
def move():g('keys?'+urllib.parse.urlencode(dict(codes='16777236,16777234,16777236,16777234',interval=100,brief='true')))
s=g('state?brief=true');assert str(s['playingId']).startswith('810000000000000'),'Explicit fixture required'
assert s['section']=='home' and not s['opened'] and not s['modalDepth']
try:
 act('activate','');wait(lambda s:s['window_active']);act('animations','true');act('focus','home-card-0');g('control?tracePerformance=true&traceGpu=true&brief=true');move()
 s=wait(lambda s:s['gpu_timer']['status'] in ['active','unsupported']);evidence['initial']=s
 timer=s['gpu_timer'];assert timer['requested']
 if timer['status']=='active':
  s=wait(lambda s:len(s['gpu_timer']['samples'])>=2);timer=s['gpu_timer'];evidence['positive']=s
  spans={x['frame_id']:x for x in s['frame_spans_ms']};assert any(x['frame_id'] in spans for x in timer['samples'])
  for x in timer['samples']:
   assert x['gpu_elapsed_ms']>0 and x['cpu_drain_ms']>=0 and x['resolved_frame_id']>=x['frame_id']
   assert isinstance(x['gpu_begin_ns'],str) and isinstance(x['gpu_end_ns'],str)
 else:
  assert timer['reason'] and not timer['allocated'] and timer['submitted']==0 and not timer['samples']
  assert not a.require_active,'Native timestamps unsupported; positive measurement remains unverified'
 epoch=timer['reset_epoch'];g('reset?brief=true');move()
 s=wait(lambda s:s['gpu_timer']['reset_epoch']>epoch and s['gpu_timer']['status']==timer['status']);evidence['reset']=s
 if timer['status']=='unsupported':assert not s['gpu_timer']['samples'] and s['gpu_timer']['submitted']==0
 g('control?traceGpu=false&brief=true');move();s=wait(lambda s:s['gpu_timer']['status']=='disabled');assert not s['gpu_timer']['allocated']
 g('reset?brief=true');move();s=wait(lambda s:s['frames']>3 and s['gpu_timer']['status']=='disabled');evidence['disabled']=s
 assert not s['gpu_timer']['samples'] and s['gpu_timer']['submitted']==0
 assert s['focusedId'].startswith('home-card-') and s['mediaError']==''
 print('PASS native GPU lifecycle; status:',timer['status'],'positive native timing:',timer['status']=='active')
finally:
 g('control?traceGpu=false&brief=true')
 a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(evidence,indent=2))
