"""Fixture-only controlled motion baseline on an explicitly running probe.

The first use of the adjacent home card is retained. The initial menu opening is
recorded separately (fresh-process/cold rendering is not guaranteed) before the repeated open/close window. Works with a visible desktop window or an externally started headless Android
emulator. Never launches, installs or discovers devices. Saved screenshots need
visual inspection before results can be called a complete rendering workload.
GUI/render-loop intervals and swap callbacks are not physical display FPS.
"""
import argparse,base64,json,time,urllib.parse,urllib.request
from pathlib import Path
p=argparse.ArgumentParser(__doc__)
p.add_argument('--url',default='http://127.0.0.1:54213/')
p.add_argument('--output',type=Path,required=True)
p.add_argument('--runs',type=int,choices=range(1,9),default=4)
a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True);rows=[]
def get(path='state?brief=true'):
 return json.load(urllib.request.urlopen(a.url.rstrip('/')+'/'+path,timeout=15))
def act(name,value):
 return get('action?'+urllib.parse.urlencode(dict(name=name,value=str(value),brief='true')))
def wait(test):
 end=time.monotonic()+30;s={}
 while time.monotonic()<end:
  try:
   s=get()
   if test(s):return s
  except OSError:pass
  time.sleep(.03)
 raise AssertionError({k:s.get(k) for k in ['section','focusedId','opened','mediaError','window_active']})
def click(id):
 act('focus',id);assert get()['focusedId']==id
 assert get('key?code=16777221&brief=true')['key_posted']
def home():
 while get()['opened'] or get()['modalDepth']:
  act('key',16777216);time.sleep(.25)
 act('section','home');wait(lambda s:s['section']=='home' and not s['loading'] and s['progress']==0)
 act('focus','home-card-0');wait(lambda s:s['playingId']=='8100000000000000000' and not s['mediaLoading'] and s['decodedFrames']>5 and not s['sharedSpringTicking'])
def save():
 (a.output/'results.json').write_text(json.dumps({'windows':rows,'visual_validation':'manual inspection required'},indent=2))
def record(run,kind,before):
 after=get('metrics');elapsed=(after['snapshot_ms']-before['snapshot_ms'])/1000
 valid=before['window_active'] and after['window_active'] and before['inactive_transitions']==after['inactive_transitions']
 settled=before['progress']==(0 if kind=='home-focus' else 1) and after['progress']==before['progress']
 stable=before['mediaGeneration']==after['mediaGeneration'] and before['playingId']==after['playingId']
 delivered=after['decodedFrames']-before['decodedFrames']
 ticks=after['gui_ticks_ms'];gaps=[y-x for x,y in zip(ticks,ticks[1:])]
 motions=[m['dt_ms'] for m in after['motion_frames_ms'] if m['steps']]
 row=dict(run=run,kind=kind,elapsed=elapsed,valid=valid,settled=settled,stable_source=stable,gui_video_hz=delivered/elapsed,
  gui_max_ms=max(gaps or [0]),motion_max_ms=max(motions or [0]),before=before,after=after)
 rows.append(row);save()
 assert valid and settled and stable and delivered>0 and not after['mediaError'],row
 print(run,kind,round(row['gui_max_ms'],2),round(row['motion_max_ms'],2),round(row['gui_video_hz'],2),flush=True)
s=wait(lambda s:s.get('ready') and s.get('playingId'))
assert str(s['playingId']).startswith('810000000000000'),'Explicit fixture required'
act('activate','');act('mode',1);act('animations','true');act('audioMix',0)
get('control?prewarmPanels=true&tracePerformance=true&motionTrace=true&brief=true')
wait(lambda s:s['window_active'] and s['menuWarmComplete'])
(a.output/'system.json').write_text(json.dumps(get('system'),indent=2))
try:
 for run in range(a.runs):
  for kind in ['home-focus','speed-menu']:
   act('activate','');wait(lambda s:s['window_active']);home()
   if kind=='speed-menu':
    click('home-card-0');wait(lambda s:s['opened'] and s['progress']==1)
    if get('state')['playbackState']!=1:click('player-center')
    get('control?controlsVisible=true&brief=true');act('focus','player-speed')
   if run==0:
    if kind=='speed-menu':
     time.sleep(1);get('reset?brief=true');first=get('metrics')
     click('player-speed');wait(lambda s:s['modalDepth']==1);time.sleep(.6)
     record(run,'speed-menu-initial',first)
    s=get('screenshot?full=true');(a.output/(kind+'.png')).write_bytes(base64.b64decode(s.pop('png')))
    (a.output/(kind+'-state.json')).write_text(json.dumps(s,indent=2))
    if kind=='speed-menu':
     get('key?code=16777216&brief=true');wait(lambda s:s['modalDepth']==0);time.sleep(.3)
   time.sleep(1);get('reset?brief=true');before=get('metrics')
   if kind=='home-focus':
    query=urllib.parse.urlencode(dict(codes=','.join(['16777236','16777234']*20),interval=80,brief='true'))
    assert get('keys?'+query)['sequence_accepted'];wait(lambda s:not s['sequence_active']);time.sleep(.5)
   else:
    for _ in range(2):
     click('player-speed');wait(lambda s:s['modalDepth']==1);time.sleep(.6)
     get('key?code=16777216&brief=true');wait(lambda s:s['modalDepth']==0);time.sleep(.3)
   record(run,kind,before)
 print('PASS',len(rows),'valid motion windows; inspect saved pictures before performance claims')
finally:
 save()
