"""Modal, retry, resume and IME acceptance on the isolated emulator UI."""
import argparse,base64,http.client,json,subprocess,time,urllib.parse,urllib.request
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--adb',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True)
ADB=[str(a.adb),'-s','emulator-5560'];assert subprocess.check_output(ADB+['emu','avd','name'],text=True).splitlines()[0]=='HongguoTV_Low'
BASE='http://127.0.0.1:54213/';checks=[]
def get(path='state'):return json.load(urllib.request.urlopen(BASE+path,timeout=30))
def action(name,value):return get('action?'+urllib.parse.urlencode({'name':name,'value':str(value)}))
def key(code,count=1):
 for _ in range(count):subprocess.run(ADB+['shell','input','keyevent',str(code)],check=True,stdout=subprocess.DEVNULL);time.sleep(.2)
def wait(predicate,timeout=14):
 end=time.monotonic()+timeout;s={}
 while time.monotonic()<end:
  try:s=get()
  except (OSError,http.client.HTTPException):time.sleep(.15);continue
  if predicate(s):return s
  time.sleep(.15)
 raise AssertionError({k:v for k,v in s.items() if k not in ['frame_swapped_ms','focusTargets']})
def check(name,predicate):
 s=wait(predicate);checks.append({'case':name,'focusedId':s.get('focusedId'),'modalDepth':s.get('modalDepth')});print('PASS',name,flush=True);return s
def section(name):action('section',name);wait(lambda s:s['section']==name and not s['loading']);time.sleep(.4)
def focus(name):action('focus',name);wait(lambda s:s['focusedId']==name)
def fixture(**values):
 req=urllib.request.Request('http://127.0.0.1:54212/__test/control',json.dumps(values).encode(),{'Content-Type':'application/json'});json.load(urllib.request.urlopen(req))
def shot(name):
 s=get('screenshot?full=true');(a.output/(name+'.png')).write_bytes(base64.b64decode(s['png']))
try:
 wait(lambda s:s['ready']);action('mode',1);action('animations','true');section('home');focus('home-card-0');wait(lambda s:s['decodedFrames']>5);key(23);wait(lambda s:s['opened'] and s['progress']==1)
 focus('player-interactions');key(23);wait(lambda s:s['modalTitle']=='互动');focus('modal-1-option-4');key(23)
 check('Comments opens after interaction menu retires',lambda s:s['modalTitle']=='评论' and s['modalDepth']==1)
 wait(lambda s:any(x['id']=='modal-1-comment-reply-0' for x in s['focusTargets']));focus('modal-1-comment-reply-0');key(23)
 check('Reply retains parent modal',lambda s:s['modalTitle']=='回复' and s['modalDepth']==2);shot('nested-reply')
 key(4);check('Back restores parent comment focus',lambda s:s['modalTitle']=='评论' and s['focusedId']=='modal-1-comment-reply-0')
 focus('modal-1-compose');key(23);check('Compose opens third UI layer',lambda s:s['modalTitle']=='发表评论' and s['modalDepth']==2)
 key(4);check('Compose Back restores parent without leaving playback',lambda s:s['modalTitle']=='评论' and s['focusedId']=='modal-1-compose' and s['opened'])
 key(4);check('Comments Back restores player',lambda s:s['modalDepth']==0 and s['opened'])
 focus('player-quality');key(23);check('Quality menu opens',lambda s:s['modalTitle']=='清晰度');shot('quality');key(4)
 check('Previous disabled at first episode',lambda s:not any(x['id']=='player-previous' for x in s['focusTargets']))
 focus('player-next');key(23);check('Next episode loads',lambda s:s['episode']==2 and not s['mediaLoading'])
 focus('player-previous');key(23);check('Previous episode loads',lambda s:s['episode']==1 and not s['mediaLoading'])
 key(4);key(4);wait(lambda s:not s['opened'] and s['progress']==0)
 entries=json.load(urllib.request.urlopen('http://127.0.0.1:54212/api/v1/library'))['data']['entries']
 resume=next(x for x in entries if x['drama']['series_id']=='8100000000000000003')
 req=urllib.request.Request('http://127.0.0.1:54212/api/v1/library',json.dumps(dict(action='progress',drama=resume['drama'],episode=4,position=32.4,duration=120,completed=False)).encode(),{'Content-Type':'application/json'});json.load(urllib.request.urlopen(req))
 section('favorites');focus('catalog-card-3');key(23);check('Favorite resumes saved episode',lambda s:s['opened'] and s['episode']==4 and not s['mediaLoading']);check('Favorite resumes saved position',lambda s:s['videoPosition']>=32000);key(4);key(4);wait(lambda s:not s['opened'])
 section('browse');key(23);subprocess.run(ADB+['shell','input','text','demo'],check=True);time.sleep(1)
 key(66);check('IME Search leaves results on page',lambda s:s['modalDepth']==0 and s['section']=='browse' and not s['loading']);shot('search-keyboard-done')
 focus('catalog-card-6');key(19);check('Search second row Up reaches first row',lambda s:s['focusedId']=='catalog-card-0');key(19,12);check('First row Up reaches search without lateral key',lambda s:s['focusedId'] in ['search-input','search-submit','search-scan'])
 fixture(fail_list=True);section('latest');check('List failure has retry focus target',lambda s:bool(s['catalogError']) and any(x['id']=='catalog-retry' for x in s['focusTargets']));fixture(fail_list=False);focus('catalog-retry');key(23);check('List retry recovers',lambda s:not s['loading'] and not s['catalogError'] and s['itemCount']>0)
 fixture(fail_play=True);focus('catalog-card-2');key(23);check('Playback failure is modal',lambda s:s['modalTitle']=='暂时无法播放');shot('playback-error');fixture(fail_play=False);focus('modal-1-option-1');key(23);check('Playback retry recovers decoded output',lambda s:s['modalDepth']==0 and not s['mediaLoading'] and s['decodedFrames']>5)
 key(4);key(4);wait(lambda s:not s['opened']);section('follows');focus('notifications');key(23);check('Notification menu opens',lambda s:s['modalTitle']=='通知');key(4);check('Notification Back restores trigger',lambda s:s['focusedId']=='notifications' and s['modalDepth']==0)
 section('settings');action('mode',0);check('Solid mode state changes',lambda s:not s['frosted']);action('mode',1);check('Frosted mode state changes',lambda s:s['frosted']);shot('settings-frosted')
 section('home');wait(lambda s:s['playingId']=='8100000000000000000' and not s['fromCard'] and not s['mediaLoading'] and s['decodedFrames']>5);time.sleep(.8);shot('home-frosted')
finally:
 fixture(fail_list=False,fail_play=False,empty=False,suggest_delay=0)
 (a.output/'edge-results.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2));print('Saved',len(checks),'passed cases',flush=True)
