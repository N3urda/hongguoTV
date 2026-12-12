"""Behavior acceptance through actual emulator D-pad events; never selects a TV."""
from pathlib import Path
import argparse,json,time,subprocess,urllib.request,urllib.parse,urllib.error,base64,http.client
p=argparse.ArgumentParser();p.add_argument('--adb',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--port',type=int,default=54213);a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True)
ADB=[str(a.adb),'-s','emulator-5560'];assert subprocess.check_output(ADB+['emu','avd','name'],text=True).splitlines()[0]=='HongguoTV_Low'
BASE=f'http://127.0.0.1:{a.port}/';checks=[]
def get(path='state'):return json.load(urllib.request.urlopen(BASE+path,timeout=30))
def action(name,value):return get('action?'+urllib.parse.urlencode({'name':name,'value':str(value)}))
def key(code,count=1):
 for _ in range(count):subprocess.run(ADB+['shell','input','keyevent',str(code)],check=True,stdout=subprocess.DEVNULL);time.sleep(.16)
def wait(predicate,timeout=12):
 end=time.monotonic()+timeout;s={}
 while time.monotonic()<end:
  try:s=get()
  except (OSError,http.client.HTTPException):time.sleep(.15);continue
  if predicate(s):return s
  time.sleep(.12)
 raise AssertionError({k:v for k,v in s.items() if k not in ['frame_swapped_ms','focusTargets']})
def check(name,predicate):
 s=wait(predicate);checks.append({'case':name,'state':{k:v for k,v in s.items() if k not in ['frame_swapped_ms','focusTargets']}});print('PASS',name,flush=True);return s
def shot(name):
 wait(lambda s:s['progress']==(1 if s['opened'] else 0),8)
 time.sleep(.25)
 s=get('screenshot?full=true');(a.output/(name+'.png')).write_bytes(base64.b64decode(s.pop('png')))
def section(name):action('section',name);wait(lambda s:s['section']==name and not s['loading']);time.sleep(.45)
def focus(name):action('focus',name);wait(lambda s:s['focusedId']==name)
try:
 wait(lambda s:s['ready'] and s['itemCount']>0)
 action('mode',1);action('animations','true')
 wait(lambda s:s['decodedFrames']>5)
 focus('side-home');key(23);check('Sidebar confirm enters current card',lambda s:s['focusedId']=='home-card-0');shot('home')
 key(19);check('Home card Up enters actions',lambda s:s['focusedId']=='home-mute')
 key(19);check('Actions Up enters top tabs',lambda s:s['focusedId'].startswith('home-top'))
 key(19,3);check('Top Up remains in page',lambda s:s['focusedLayer']=='page' and s['focusedId'].startswith('home-top'))
 key(20,2);check('Down restores card row',lambda s:s['focusedId']=='home-card-0')
 key(22);check('Horizontal card focus',lambda s:s['focusedId']=='home-card-1')
 wait(lambda s:s['portrait'] and s['decodedFrames']>5);shot('home-portrait')
 key(23);check('Portrait card enters same player',lambda s:s['opened'] and s['focusedId']=='player-center');shot('player-portrait')
 key(20);check('Center Down enters button row',lambda s:s['focusedId']=='player-episodes')
 key(20);check('Buttons Down enters track',lambda s:s['focusedId']=='player-track')
 key(19);check('Track Up restores buttons',lambda s:s['focusedId']=='player-episodes')
 key(19);check('Buttons Up enters center',lambda s:s['focusedId']=='player-center')
 before=get()['videoPosition'];key(22);check('Center Right seeks',lambda s:s['videoPosition']>before+7000)
 focus('player-speed');key(23);check('Speed menu is focused',lambda s:s['modalTitle']=='播放倍速' and s['focusedLayer']=='modal-1');shot('speed')
 key(20);key(22);key(23);check('Select 1.25x closes menu and restores trigger',lambda s:s['modalDepth']==0 and s['focusedId']=='player-speed' and s['playbackRate']==1.25)
 focus('player-episodes');key(23);check('Episode menu opens',lambda s:s['modalTitle']=='选集');shot('episodes')
 key(22);key(23);check('Episode selection plays second episode',lambda s:s['modalDepth']==0 and s['episode']==2 and not s['mediaLoading'])
 focus('player-details');key(23);check('Details has its own focus layer',lambda s:s['focusedLayer']=='detail');shot('details')
 key(4);check('Details Back preserves playback and hidden sidebar',lambda s:s['opened'] and s['focusedId']=='player-details' and s['modalDepth']==0)
 focus('player-interactions');key(23);check('Interaction menu opens',lambda s:s['modalTitle']=='互动');shot('interactions')
 key(4);check('Modal Back closes before player',lambda s:s['modalDepth']==0 and s['opened'])
 key(4);check('First player Back hides controls',lambda s:s['opened'] and not s['controlsVisible'])
 key(4);check('Second player Back restores originating card',lambda s:not s['opened'] and s['focusedId']=='home-card-1')
 key(4);check('Page Back enters sidebar',lambda s:s['focusedLayer']=='sidebar')
 key(4);check('Sidebar Back opens exit confirmation',lambda s:s['modalTitle']=='退出红果 TV？')
 key(4);check('Exit dialog Back dismisses',lambda s:s['modalDepth']==0 and s['focusedLayer']=='sidebar')
 section('browse');check('Browse entry focuses search',lambda s:s['focusedId']=='search-input');key(4);focus('browse-filter');key(23);check('Browse filters expand',lambda s:any(x['id']=='filter-0-0' for x in s['focusTargets']));shot('browse-filters')
 focus('filter-0-0');key(20,3);key(19,3);check('Filter vertical round trip',lambda s:s['focusedId'].startswith('filter-0-'))
 focus('catalog-card-6');key(19);check('Grid Up reaches first row',lambda s:s['focusedId']=='catalog-card-0')
 key(19,12);check('Repeated Up reaches search header',lambda s:s['focusedId'] in ['search-input','search-submit','search-scan'])
 section('rank');shot('rank');focus('rank-filter');key(23);check('Opening rank filters enters conditions',lambda s:s['focusedId'].startswith('rank-panel-'))
 focus('catalog-card-0');key(20,3);check('Rank Down stays in results lane',lambda s:s['focusedId']=='catalog-card-3')
 key(19,3);check('Rank Up stays in results lane',lambda s:s['focusedId']=='catalog-card-0')
 for name in ['latest','history','favorites','follows','account','settings']:
  section(name);check(name+' has usable page entry',lambda s:s['focusedLayer']=='page' and any(x['id']==s['focusedId'] for x in s['focusTargets']));shot(name)
 key(20,10);check('Settings focus scrolls down',lambda s:s['pageOffset']>100)
 key(19,14);check('Settings top remains in page',lambda s:s['focusedLayer']=='page')
 action('mode',0);check('Solid mode selected',lambda s:not s['frosted']);shot('settings-solid');action('mode',1)
 action('animations','false');section('browse');focus('catalog-card-0');key(20,2);check('Animation-off grid traversal works',lambda s:s['focusedId']=='catalog-card-12');action('animations','true')
 section('home');focus('home-top-4');old=get()['playingId'];key(23);wait(lambda s:s['itemCount']>0 and not s['loading']);focus('home-card-0');check('Change batch uses new identities',lambda s:s['playingId']!=old)
finally:
 (a.output/'remote-results.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2))
 print('Saved',len(checks),'passed cases',flush=True)
