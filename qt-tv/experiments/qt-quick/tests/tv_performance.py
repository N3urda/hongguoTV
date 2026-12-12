"""Matched Qt TV workload, using synchronous navigation through the existing test probe.

Run only when the TV is available for testing. Requires the independent Qt trial
and opt-in single-peer probe; never opens or installs apps or touches ADB devices.
Mode sequence is solid/frosted/frosted/solid. Both retain the home background blur.
The probe serializes results on every input, so timings include test overhead;
frameSwapped and frame-loop duration are not screen presentation or CPU-only time.
"""
import argparse,json,time,urllib.request,urllib.parse,base64,traceback
from pathlib import Path
parser=argparse.ArgumentParser(description="Explicit foreground TV Qt performance test; completion callbacks are not display FPS.")
parser.add_argument('--host',required=True,help='TV address; probe must already be explicitly enabled for this computer')
parser.add_argument('--port',type=int,default=54213)
parser.add_argument('--output',type=Path,required=True)
parser.add_argument('--idle-seconds',type=int,default=0,help='Optional no-input sustained preview after the paired workload')
args=parser.parse_args()
W=args.output;W.mkdir(parents=True,exist_ok=True)
B=f'http://{args.host}:{args.port}/';results=[];seek_counter=1000
def get(p='state'):return json.load(urllib.request.urlopen(B+p,timeout=8))
def act(n,v):return get('action?'+urllib.parse.urlencode(dict(name=n,value=str(v))))
def wait(f,t=40):
 end=time.monotonic()+t;s={}
 while time.monotonic()<end:
  s=get()
  if f(s):return s
  time.sleep(.2)
 raise RuntimeError('State wait failed '+str(brief(s)))
def brief(s):
 keys=['graphics_api','window_active','section','opened','frosted','mediaLoading','mediaError','videoError','playingId','episode','videoPosition','videoDuration','decodedFrames','focusedId','focusedLayer','progress','controlsVisible','portrait','keepAwake','playbackState','modalDepth','surface_width','surface_height','dpr']
 return {k:s.get(k) for k in keys}
def focus(n):act('focus',n);wait(lambda s:s['focusedId']==n,4)
def shot(n):
 d=get('screenshot?full=true');(W/(n+'.png')).write_bytes(base64.b64decode(d.pop('png')));(W/(n+'.json')).write_text(json.dumps(brief(d),ensure_ascii=False,indent=2))
def save(): (W/'measurements.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
def prepare(mode):
 global seek_counter
 s=get()
 while s['modalDepth']:act('key',16777216);s=get()
 if s['opened']:
  act('key',16777216);s=get()
  if s['opened']:act('key',16777216)
 if s['section']!='home':act('section','home')
 focus('home-card-0');act('animations','true');act('mode',mode)
 s=wait(lambda s:s['window_active'] and not s['mediaLoading'] and not s['mediaError'] and s['decodedFrames']>20)
 seek_counter+=1
 get('control?testSeek='+str(seek_counter));time.sleep(.7)
 wait(lambda s:s['videoPosition']<10000 and not s['mediaError'],15)
 time.sleep(1)
 return get()
def measure(run,mode,scene):
 prepare(mode);before=get();get('reset');start=time.monotonic();events=[]
 def key(k,d=.12):
  events.append({'t':time.monotonic()-start,'key':k});act('key',{11:16777235,12:16777237,13:16777234,14:16777236,15:16777221,16:16777216}[k]);time.sleep(d)
 if scene=='idle-preview':time.sleep(6)
 elif scene=='card-focus':
  for _ in range(24):key(14,.10);key(13,.10)
  time.sleep(.7)
 elif scene=='sidebar':
  for _ in range(7):key(13,.38);key(14,.38)
  time.sleep(.7)
 elif scene=='preview-player-return':
  for _ in range(3):
   key(15,1.0);s=get()
   if not s['opened']:raise RuntimeError('Could not enter player')
   key(16,.18);s=get()
   if s['opened']:key(16,.95)
   else:time.sleep(.95)
   if get()['opened']:raise RuntimeError('Could not return')
 wall=time.monotonic()-start;after=get();stamps=after['frame_swapped_ms'];gaps=[b-a for a,b in zip(stamps,stamps[1:])];total=sum(gaps);valid=all([after['window_active'],not after['mediaError'],not after['mediaLoading'],after['graphics_api']=='OpenGL',before['playingId']==after['playingId'],before['episode']==after['episode'],after['decodedFrames']>before['decodedFrames'],after['videoPosition']>before['videoPosition'],after['frosted']==bool(mode)])
 summary={k:after.get(k) for k in ['swap_fps','swap_p95_ms','swap_max_ms','cpu_frame_p95_ms','cpu_frame_max_ms']}
 summary.update(frames=len(stamps),wall_seconds=wall,frame_callbacks_per_wall_second=len(stamps)/wall,gaps_over_33_3=sum(g>1000/30 for g in gaps),gaps_over_50=sum(g>50 for g in gaps),gaps_over_100=sum(g>100 for g in gaps),gaps_over_200=sum(g>200 for g in gaps),gap_count=len(gaps),gap_time_over_33_3_ratio=sum(g for g in gaps if g>1000/30)/total if total else 0,decoded_fps=(after['decodedFrames']-before['decodedFrames'])/wall)
 row=dict(input_method='synchronous Qt navigation probe',run=run,mode='frosted' if mode else 'solid',scene=scene,valid=valid,before=brief(before),after=brief(after),summary=summary,input_events=events,frame_swapped_ms=stamps);results.append(row);save();print(run,mode,scene,'VALID' if valid else 'INVALID',json.dumps(summary),flush=True)
 if not valid:raise RuntimeError('Invalid window '+str(brief(after)))
try:
 prepare(1);shot('video-check-a');time.sleep(1);shot('video-check-b')
 for run,mode in enumerate([0,1,1,0]):
  for scene in ['idle-preview','card-focus','sidebar','preview-player-return']:measure(run,mode,scene)
 prepare(1);shot('final-home')
 if args.idle_seconds>0:
  before=get()
  if before['videoDuration']-before['videoPosition']<(args.idle_seconds+5)*1000:
   raise RuntimeError('Clip too short for a single-source sustained window')
  get('reset');start=time.monotonic();time.sleep(args.idle_seconds);after=get();wall=time.monotonic()-start
  valid=after['window_active'] and not after['mediaError'] and not after['mediaLoading'] and before['playingId']==after['playingId'] and before['episode']==after['episode'] and after['decodedFrames']>before['decodedFrames'] and after['videoPosition']>before['videoPosition']
  long=dict(valid=valid,wall_seconds=wall,before=brief(before),after=brief(after),summary={k:after.get(k) for k in ['swap_fps','swap_p95_ms','swap_max_ms','cpu_frame_p95_ms','cpu_frame_max_ms','frames']},frame_swapped_ms=after['frame_swapped_ms'])
  (W/'idle-long.json').write_text(json.dumps(long,indent=2))
  if not valid:raise RuntimeError('Sustained window did not preserve active healthy playback')
 (W/'done.json').write_text(json.dumps({'completed':True,'windows':len(results)}));print('DONE',flush=True)
except Exception:
 (W/'error.txt').write_text(traceback.format_exc());raise
finally:
 try:act('mode',1)
 except Exception:pass
 save()
