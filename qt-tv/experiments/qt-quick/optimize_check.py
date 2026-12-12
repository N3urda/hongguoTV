"""Same-binary Qt A/B, frozen-frame visual parity, emulator only.
Requires fixture, --display 2 launch, reverse 54212 and forward 54213.
"""
from pathlib import Path
import argparse,base64,json,os,statistics,subprocess,time,urllib.parse,urllib.request
from PIL import Image,ImageChops,ImageStat
R=Path(__file__).resolve().parents[2]
p=argparse.ArgumentParser();p.add_argument('mode',choices=['visual','bench']);p.add_argument('--case',default='');p.add_argument('--portrait',action='store_true');p.add_argument('--scenes',default='focus,sidebar,preview-return,card-return');p.add_argument('--sequence',default='before,after,after,before,before,after');p.add_argument('--output',type=Path,default=R.parent/'work/qt-optimization-2026-11-12');a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True)
ADB=[str(R.parent/'work/android-build/sdk/platform-tools/adb'),'-s','emulator-5560']
def call(path='/state',**params):
 with urllib.request.urlopen('http://127.0.0.1:54213'+path+'?'+urllib.parse.urlencode({k:str(v).lower() for k,v in params.items()}),timeout=30) as r:return json.load(r)
def small(d):return {k:v for k,v in d.items() if k not in ('frame_swapped_ms','png')}
def control(**p):return call('/control',**p)
def flags(after):return control(optimizeVideo=after,optimizeCards=after,cullCards=after,nativeCardVideo=False)
def key(k,delay=.2):subprocess.run(ADB+['shell','input','keyevent',str(k)],check=True,stdout=subprocess.DEVNULL);time.sleep(delay)
def shot(name):
 d=call('/screenshot',full=True);file=a.output/(name+'.png');file.write_bytes(base64.b64decode(d['png']));return file
end=time.monotonic()+30
while True:
 try:
  if call()['decodedFrames']>20:break
 except Exception:pass
 if time.monotonic()>end:raise RuntimeError('Qt not ready')
 time.sleep(.2)
if a.mode=='visual':
 results=json.loads((a.output/'visual-results.json').read_text()) if a.case else []
 for portrait in (False,True):
  control(portrait=portrait,freezeVideo=False,visualProgress=-1,opened=False,fromCard=False,focusRow=3,currentCard=0)
  time.sleep(1);control(freezeVideo=True);control(testSeek=10000 if portrait else 12000);time.sleep(.7)
  cases=[('preview',0,False,False),('sidebar',0,False,True),('player',1,False,False),('card-quarter',.25,True,False),('card-half',.5,True,False),('card-return',.75,True,False)]
  for name,t,card,expanded in cases:
   if a.case and name!=a.case:continue
   control(visualProgress=-1,opened=False,fromCard=card,expanded=False,focusRow=3)
   if card:key(23,.6)
   elif t==1:control(opened=True)
   control(visualProgress=t,expanded=expanded);time.sleep(.65)
   files=[];states=[]
   for enabled in (False,True):
    flags(enabled);time.sleep(.45);files.append(shot(('portrait-' if portrait else 'landscape-')+name+('-after' if enabled else '-before')));states.append(small(call()))
   old,new=[Image.open(f).convert('RGB') for f in files];diff=ImageChops.difference(old,new);mean=sum(ImageStat.Stat(diff).mean)/3
   # Compare card row separately so small controls cannot disappear in a full-screen average.
   roi=ImageStat.Stat(diff.crop((480,1400,3840,2160)));row_mean=sum(roi.mean)/3
   item={'portrait':portrait,'case':name,'mean_abs_rgb_255':mean,'card_band_mean_abs_rgb_255':row_mean,'before':states[0],'after':states[1]};results=[r for r in results if (r['portrait'],r['case'])!=(portrait,name)];results.append(item)
   (a.output/'visual-results.json').write_text(json.dumps(results,ensure_ascii=False,indent=2));print(name,portrait,round(mean,3),round(row_mean,3),flush=True)
 control(visualProgress=-1,opened=False,freezeVideo=False,fromCard=False,expanded=False,portrait=False,focusRow=3);flags(True)
else:
 results=[]
 for run,mode in enumerate(a.sequence.split(',')):
  after=mode=='after'
  control(visualProgress=-1,opened=False,freezeVideo=False,fromCard=False,expanded=False,portrait=a.portrait,currentCard=0,focusRow=3)
  flags(after);time.sleep(1.5)
  subprocess.run(['osascript','-e','tell application "System Events" to set frontmost of process "qemu-system-aarch64" to true'],stdout=subprocess.DEVNULL)
  for scene in a.scenes.split(','):
   control(opened=False,fromCard=scene=='card-return',expanded=False,currentCard=0,focusRow=3);time.sleep(.6)
   before=small(call());call('/reset');start=time.monotonic()
   if scene=='focus':
    for i in range(24):key(22 if i%8<4 else 21,.17)
   elif scene=='sidebar':
    for i in range(6):control(focusRow=0,expanded=True);time.sleep(.45);key(22,.45)
   else:
    for i in range(3):
     control(focusRow=3);key(23,.9);assert call()['opened'];key(4,.45)
     if call()['opened']:key(4,.9)
     assert not call()['opened']
   elapsed=time.monotonic()-start;d=call();assert not d['videoError'] and d['surface_width']==3840 and d['surface_height']==2160
   assert not d['nativeCardVideo']
   assert d['optimizeVideo']==after and d['optimizeCards']==after and d['cullCards']==after
   result={'run':run,'after':after,'scene':scene,'elapsed':elapsed,'before':before,'after_state':small(d),'raw':d}
   results.append(result);(a.output/'ab.json').write_text(json.dumps(results,indent=2));print(run,after,scene,'cpuP95',d.get('cpu_frame_p95_ms'),'gapP95',d.get('swap_p95_ms'),'geometry',d['videoGeometryChanges'],flush=True)
  (a.output/f'memory-{run}.txt').write_text(subprocess.check_output(ADB+['shell','dumpsys','meminfo','com.hongguotv.qt.trial'],text=True))
 summary=[]
 for after in (False,True):
  for scene in a.scenes.split(','):
   rows=[r for r in results if r['after']==after and r['scene']==scene];keys=('cpu_frame_p95_ms','cpu_frame_max_ms','swap_p95_ms','swap_max_ms','videoGeometryChanges','activeCardCount')
   summary.append({'after':after,'scene':scene,**{k:statistics.median(r['after_state'][k] for r in rows) for k in keys},'all_video_ok':all(not r['after_state']['videoError'] for r in rows)})
 (a.output/'ab-summary.json').write_text(json.dumps(summary,indent=2));flags(True);print(json.dumps(summary,indent=2))
