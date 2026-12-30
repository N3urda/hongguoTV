"""Matched first-open/reused menu latency with cold/prewarmed A/B/B/A.

Desktop process is owned by this test; an occupied port is rejected. Requires
explicit fixture.py data on localhost:54212, never installs or targets devices.
Record GUI ticks separately from render-loop spans and swap callbacks. Observed
foreground loss aborts rather than being averaged into results. No per-frame
logging or sampling is enabled in these comparison windows.
"""
import json,os,subprocess,time,urllib.request,urllib.parse,socket,argparse
from pathlib import Path
parser=argparse.ArgumentParser(__doc__);parser.add_argument('--binary',type=Path,required=True);parser.add_argument('--output',type=Path,required=True);parser.add_argument('--runs',type=int,choices=range(1,5),default=4);args=parser.parse_args();W=args.output;W.mkdir(parents=True,exist_ok=True);B='http://127.0.0.1:54213/';binary=args.binary.resolve()
def g(p='state'):return json.load(urllib.request.urlopen(B+p,timeout=6))
def a(n,v):return g('action?'+urllib.parse.urlencode(dict(name=n,value=str(v))))
def wait(f):
 end=time.monotonic()+25;s={}
 while time.monotonic()<end:
  try:
   s=g()
   if f(s):return s
  except OSError:pass
  time.sleep(.04)
 raise AssertionError(str({k:s.get(k) for k in ['focusedId','mediaError','modalTitle','window_active']}))
def click(n):a('focus',n);wait(lambda s:s['focusedId']==n);a('key',16777221)
def close_owned():
 while g()['modalDepth']:a('key',16777216);time.sleep(.25)
 while g()['opened']:a('key',16777216);time.sleep(.25)
 wait(lambda s:s['progress']==0);a('section','home');a('focus','side-home');a('key',16777216)
 wait(lambda s:any(n['id']=='modal-1-option-1' for n in s['focusTargets']))
 a('focus','modal-1-option-1')
 try:a('key',16777221)
 except OSError:pass
rows=[]
for run,warm in enumerate([False,True,True,False][:args.runs]):
 try:
  with socket.create_connection(('127.0.0.1',54213),timeout=.2):pass
 except OSError:pass
 else:raise RuntimeError('Probe already occupied')
 log=(W/f'run-{run}.log').open('w');proc=subprocess.Popen([str(binary)],env=dict(os.environ,HONGGUO_QT_SERVICE='http://127.0.0.1:54212'),stdout=log,stderr=log)
 try:
  wait(lambda s:'ready' in s);g('control?prewarmPanels='+str(warm).lower()+'&tracePerformance=true');a('activate','');a('mode',1);a('animations','true');a('audioMix',0)
  wait(lambda s:s['ready'] and s['decodedFrames']>5);assert str(g()['playingId']).startswith('810000000000000')
  if warm:wait(lambda s:s['menuWarmComplete'])
  else:assert g()['panelPrewarmed']==0,'Cold capture began too late'
  click('home-card-0');wait(lambda s:s['progress']==1);time.sleep(.25)
  for kind in ['episodes','quality','speed','interactions','dialogueMix']:
   for opening in ['first','reused']:
    a('activate','');g('control?controlsVisible=true');a('focus','player-'+kind);wait(lambda s:s['focusedId']=='player-'+kind)
    before=g('reset');t=time.monotonic();a('key',16777221);ready=wait(lambda s:s['modalDepth']==1 and s['focusedId'].startswith('modal-1-'));latency=(time.monotonic()-t)*1000;time.sleep(.7);s=g()
    row=dict(run=run,warm=warm,kind=kind,opening=opening,ready_ms=latency,valid=before['window_active'] and s['window_active'] and before['inactive_transitions']==s['inactive_transitions'],**{k:s.get(k) for k in ['gui_ticks_ms','frame_swapped_ms','frame_spans_ms','performanceEvents','panelTimings','panelCreates','panelReuses','swap_max_ms','cpu_frame_max_ms']});rows.append(row);(W/'results.json').write_text(json.dumps(rows,indent=2));print(run,warm,kind,opening,row['valid'],round(latency,2),s.get('swap_max_ms'),flush=True)
    assert row['valid'],'Foreground changed'
    a('key',16777216);wait(lambda s:s['modalDepth']==0);time.sleep(.25)
 finally:
  close_owned()
  proc.wait(timeout=15);log.close()
