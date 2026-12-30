"""Qt retained-video and remote-navigation checks, emulator only."""
from pathlib import Path
import sys,time,json,subprocess,urllib.request,urllib.parse,base64,os,io
from PIL import Image,ImageChops,ImageStat
R=Path(__file__).resolve().parents[2];W=Path(os.environ.get('HONGGUO_QT_OUTPUT', R.parent/'work/qt-trial-2026-11-12'));W.mkdir(parents=True,exist_ok=True)
A=[str(R.parent/'work/android-build/sdk/platform-tools/adb'),'-s','emulator-5560']
def call(path='/state',**p):
 with urllib.request.urlopen('http://127.0.0.1:54213'+path+'?'+urllib.parse.urlencode({k:str(v).lower() for k,v in p.items()}),timeout=15) as r:return json.load(r)
def key(k):subprocess.run(A+['shell','input','keyevent',str(k)],check=True);time.sleep(.55)
def small(d):return {k:v for k,v in d.items() if k not in ['frame_swapped_ms','png']}
def shot(label):
 d=call('/screenshot');(W/(label+'.png')).write_bytes(base64.b64decode(d['png']));return small(d)
def picture_moves(label,region):
 def capture():
  d=call('/screenshot');b=base64.b64decode(d['png']);return b,Image.open(io.BytesIO(b)).convert('RGB').crop(region)
 first_bytes,first=capture()
 for attempt in range(3):
  time.sleep(1);last_bytes,last=capture();error=sum(ImageStat.Stat(ImageChops.difference(first,last)).mean)/3
  if error>.05:break
 assert error>.05, 'Video pixels stopped changing: '+label
 (W/(label+'-moving-a.png')).write_bytes(first_bytes);(W/(label+'-moving-b.png')).write_bytes(last_bytes)
 return error
rows=[]
deadline=time.monotonic()+30
while True:
 try:
  if call().get('decodedFrames',0)>20:break
 except Exception:pass
 if time.monotonic()>deadline:raise RuntimeError('Qt video not ready')
 time.sleep(.2)
call('/control',optimizeVideo=True,optimizeCards=True,cullCards=True,nativeCardVideo=False,opened=False,focusRow=3,currentCard=0,portrait=False,fromCard=False)
key(21);a=call();assert a['focusRow']==0 and a['expanded'];key(22);b=call();assert b['focusRow']==3 and not b['expanded'];rows.append({'case':'sidebar-right-restores-card','passed':True})
for portrait in [False,True]:
 call('/control',opened=False,portrait=portrait,fromCard=False,focusRow=3)
 time.sleep(2);before=call();time.sleep(3);after=call();assert after['decodedFrames']>before['decodedFrames']+20 and after['videoPosition']>before['videoPosition']+1500 and not after['videoError'];assert [after['surface_width'],after['surface_height']]==[3840,2160]
 preview=shot('qt-'+('portrait' if portrait else 'landscape')+'-preview')
 preview['video_pixel_change']=picture_moves(('portrait' if portrait else 'landscape')+'-preview',(650,20,930,380) if portrait else (300,20,700,380))
 key(23);opened=call();assert opened['opened'] and opened['progress']>.9
 playing=shot('qt-'+('portrait' if portrait else 'landscape')+'-player')
 playing['video_pixel_change']=picture_moves(('portrait' if portrait else 'landscape')+'-player',(350,20,610,380) if portrait else (300,20,700,380))
 key(4);hidden=call();assert hidden['opened'] and not hidden['controlsVisible']
 key(4);returned=call();assert not returned['opened'] and returned['focusRow']==3
 rows.append({'case':'portrait' if portrait else 'landscape','passed':True,'before':small(before),'after':small(after),'preview':preview,'player':playing,'returned':small(returned)})
call('/control',portrait=False,fromCard=True,opened=False,currentCard=0,focusRow=3)
key(23);assert call()['opened'];card_motion=picture_moves('card-player',(300,20,700,380));key(4);key(4);assert not call()['opened'];rows.append({'case':'card-origin-enter-return','passed':True,'video_pixel_change':card_motion})
call('/control',fromCard=False,portrait=False,focusRow=3,frosted=True)
(W/'qt-smoke.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2));print(json.dumps(rows,ensure_ascii=False,indent=2))
