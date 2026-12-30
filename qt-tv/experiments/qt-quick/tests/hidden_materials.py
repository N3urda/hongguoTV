"""Hidden material capture budget, consumer visibility and same-frame reveal QA.

Owns only the supplied desktop process; rejects occupied probe ports and requires
fixture.py IDs. Does not install or target devices. Revealed screenshots are
saved for pixel comparison; per-window foreground loss is rejected.
"""
import json,os,subprocess,time,urllib.request,urllib.parse,base64,argparse,socket
from pathlib import Path
parser=argparse.ArgumentParser(__doc__);parser.add_argument('--binary',type=Path,required=True);parser.add_argument('--output',type=Path,required=True);args=parser.parse_args();W=args.output;W.mkdir(parents=True,exist_ok=True);B='http://127.0.0.1:54213/';rows=[];checks=[]
def g(p='state'):return json.load(urllib.request.urlopen(B+p,timeout=8))
def a(n,v):return g('action?'+urllib.parse.urlencode(dict(name=n,value=str(v))))
def wait(f):
 end=time.monotonic()+25
 while time.monotonic()<end:
  try:
   s=g()
   if f(s):return s
  except OSError:pass
  time.sleep(.05)
 raise AssertionError(str({k:s.get(k) for k in ['focusedId','opened','backgroundCaptureActive','mediaError','progress']}))
def key(k):a('key',k);time.sleep(.23)
def click(n):a('focus',n);wait(lambda s:s['focusedId']==n);key(16777221)
def setting(n,i):
 a('section','settings');click('settings-'+n+'-'+str(i));a('section','home')
def leave():
 while g()['modalDepth'] or g()['opened']:key(16777216)
 wait(lambda s:s['progress']==0)
def close_owned():
 a('section','home');a('focus','side-home');key(16777216)
 wait(lambda s:any(n['id']=='modal-1-option-1' for n in s['focusTargets']))
 a('focus','modal-1-option-1')
 try:a('key',16777221)
 except OSError:pass
try:
 with socket.create_connection(('127.0.0.1',54213),timeout=.3):pass
except OSError:pass
else:raise RuntimeError('Probe port already owned')
log=(W/'runtime.log').open('w');proc=subprocess.Popen([str(args.binary.resolve())],env=dict(os.environ,HONGGUO_QT_SERVICE='http://127.0.0.1:54212'),stdout=log,stderr=log)
try:
 wait(lambda s:s['ready'] and s['decodedFrames']>10);assert str(g()['playingId']).startswith('810000000000000');a('activate','');a('mode',1);a('animations','true');a('audioMix',0);setting('portraitBlur',1);setting('hideSidebar',0);a('focus','home-card-1');wait(lambda s:s['portrait'] and s['decodedFrames']>5);click('home-card-1');wait(lambda s:s['progress']==1 and s['dynamicBackdropActive']);g('control?tracePerformance=true')
 for run,opt in enumerate([False,True,True,False]):
  a('activate','');g('control?optimizeHiddenMaterials='+str(opt).lower()+'&controlsVisible=false');wait(lambda s:s['backgroundCaptureActive']==(not opt));time.sleep(.1);before=g('reset');start=time.monotonic();time.sleep(2);s=g();elapsed=time.monotonic()-start;t=s['gui_ticks_ms']
  row=dict(run=run,optimized=opt,valid=before['window_active'] and s['window_active'] and before['inactive_transitions']==s['inactive_transitions'],material_hz=(s['materialCaptures']-before['materialCaptures'])/elapsed,backdrop_hz=(s['videoBackdropCaptures']-before['videoBackdropCaptures'])/elapsed,decoded_delta=s['decodedFrames']-before['decodedFrames'],gui_max=max(b-a for a,b in zip(t,t[1:])),**{k:s.get(k) for k in ['swap_max_ms','swap_p95_ms','cpu_frame_max_ms','cpu_frame_p95_ms','frame_swapped_ms','gui_ticks_ms']});rows.append(row);(W/'results.json').write_text(json.dumps(rows,indent=2));print(row['run'],opt,row['valid'],row['material_hz'],row['backdrop_hz'],row['gui_max'],flush=True)
  assert row['valid'] and row['decoded_delta']>10 and row['backdrop_hz']>20
  assert row['material_hz']==0 if opt else row['material_hz']>25
  g('control?controlsVisible=true');wait(lambda s:s['backgroundCaptureActive']);time.sleep(.3)
 checks.append('Hidden materials stop captures while video backdrop and decoding continue at original cadence')
 # Same paused frame, seek while material consumers are hidden, then reveal.
 a('animations','false');g('control?freezeVideo=true');time.sleep(.2)
 for opt in [False,True]:
  g('control?optimizeHiddenMaterials='+str(opt).lower()+'&controlsVisible=true');g('control?testSeek=3000');time.sleep(.25);g('control?controlsVisible=false');time.sleep(.15);g('control?testSeek=12000');time.sleep(.25);before=g()['materialCaptures'];shown=g('control?controlsVisible=true');assert not opt or shown['materialCaptures']==before+2;wait(lambda s:s['backgroundCaptureActive'] and s['videoPosition']>=11900);time.sleep(.08);s=g('screenshot?full=true');(W/f'reveal-{opt}.png').write_bytes(base64.b64decode(s.pop('png')));(W/f'reveal-{opt}.json').write_text(json.dumps(s,indent=2));assert not opt or s['materialCaptures']>=before+2
 checks.append('Reveal primes both texture slots after a hidden seek')
 g('control?optimizeHiddenMaterials=true');click('player-episodes');g('control?controlsVisible=false');before=g()['materialCaptures'];time.sleep(.3);assert g()['backgroundCaptureActive'] and g()['materialCaptures']>before;key(16777216);wait(lambda s:s['modalDepth']==0 and not s['backgroundCaptureActive']);checks.append('Visible modal keeps material sampling with playback controls hidden')
 leave();setting('hideSidebar',1);click('home-card-1');wait(lambda s:s['progress']==1);g('control?controlsVisible=false');before=g()['materialCaptures'];time.sleep(.3);assert g()['backgroundCaptureActive'] and g()['materialCaptures']>before;checks.append('Persistent sidebar keeps material sampling')
 leave();wait(lambda s:s['backgroundCaptureActive']);checks.append('Return to home resumes material sampling')
 print('PASS',len(checks),'behavior checks',flush=True)
finally:
 (W/'checks.json').write_text(json.dumps(checks,indent=2));leave();setting('portraitBlur',0);setting('hideSidebar',0);a('animations','true');close_owned();proc.wait(timeout=15);log.close()
