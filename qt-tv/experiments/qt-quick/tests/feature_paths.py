"""Subpage feature paths against the explicit local fixture, no real account calls."""
import argparse,base64,json,subprocess,time,urllib.parse,urllib.request
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--adb',type=Path,required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True)
ADB=[str(a.adb),'-s','emulator-5560'];assert subprocess.check_output(ADB+['emu','avd','name'],text=True).splitlines()[0]=='HongguoTV_Low'
checks=[]
def get(p='state'):return json.load(urllib.request.urlopen('http://127.0.0.1:54213/'+p,timeout=30))
def act(k,v):return get('action?'+urllib.parse.urlencode({'name':k,'value':str(v)}))
def wait(fn):
 end=time.monotonic()+15;s={}
 while time.monotonic()<end:
  s=get()
  if fn(s):return s
  time.sleep(.15)
 raise AssertionError({k:s.get(k) for k in ['section','focusedId','focusedLayer','modalTitle','modalDepth','opened','catalogError','mediaError']})
def check(label,fn):wait(fn);checks.append(label);print('PASS',label,flush=True)
def focus(v):act('focus',v);wait(lambda s:s['focusedId']==v)
def key(v):subprocess.run(ADB+['shell','input','keyevent',str(v)],check=True,stdout=subprocess.DEVNULL);time.sleep(.25)
def click(v):focus(v);key(23)
def section(v):act('section',v);wait(lambda s:s['section']==v and not s['loading']);time.sleep(.3)
def shot(n):s=get('screenshot?full=true');(a.output/(n+'.png')).write_bytes(base64.b64decode(s['png']))
try:
 wait(lambda s:s['ready'])
 section('rank');click('rank-source-1');check('Radar exposes refresh and results',lambda s:any(n['id']=='radar-refresh' for n in s['focusTargets']) and any(n['id']=='catalog-card-0' for n in s['focusTargets']));click('radar-refresh');check('Radar refresh keeps focus',lambda s:s['focusedId']=='radar-refresh');shot('radar')
 click('radar-view-1');check('Growth exposes type filters',lambda s:any(n['id']=='radar-type-0' for n in s['focusTargets']));click('radar-kind-1');click('radar-type-1');check('Growth filters retain results',lambda s:any(n['id']=='catalog-card-0' for n in s['focusTargets']));shot('radar-growth')
 section('latest');click('new-view-1');check('Calendar exposes date controls',lambda s:any(n['id']=='calendar-date-0' for n in s['focusTargets']));click('calendar-date-1');check('Calendar date keeps page focus',lambda s:s['focusedLayer']=='page');shot('calendar')
 section('follows');click('follow-view-1');check('Reservations exposes publication states',lambda s:any(n['id']=='reservation-mode-0' for n in s['focusTargets']));click('reservation-mode-1');check('Online reservations retain focus',lambda s:s['focusedLayer']=='page')
 section('account');click('account-country');check('Country menu opens',lambda s:s['modalDepth']==1);key(4);check('Country Back restores trigger',lambda s:s['focusedId']=='account-country')
 click('account-phone');check('Phone input uses modal focus',lambda s:s['modalTitle']=='手机号' and s['focusedId'].endswith('-input'));key(4);check('Phone Back stays on account page',lambda s:s['section']=='account' and s['modalDepth']==0)
 section('history');click('library-manage');check('History management opens',lambda s:s['modalDepth']==1);click('modal-1-option-0');check('Clear history requires nested confirmation',lambda s:s['modalDepth']==2);key(4);check('Cancel clear retains management',lambda s:s['modalDepth']==1);key(4);check('Management Back restores trigger',lambda s:s['focusedId']=='library-manage')
 section('home');click('home-card-0');wait(lambda s:s['opened'] and s['progress']==1 and not s['mediaLoading'] and s['decodedFrames']>5);get('control?testSeek=119000');check('Natural media end advances to next episode',lambda s:s['episode']==2 and not s['mediaLoading'] and s['decodedFrames']>5 and s['videoPosition']<10000);click('player-details');wait(lambda s:s['focusedLayer']=='detail');click('actor-0');check('Actor works opens card grid',lambda s:s['modalTitle']=='演员一');click('modal-1-card-1');check('Selecting actor work keeps detail page',lambda s:s['modalDepth']==0 and s['focusedLayer']=='detail');shot('actor-detail');key(4);wait(lambda s:s['opened']);key(4);key(4);wait(lambda s:not s['opened']);section('home');check('Return from grid restores home preview geometry',lambda s:not s['fromCard'] and s['playingId']=='8100000000000000000' and s['decodedFrames']>5)
finally:
 (a.output/'feature-results.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2));print('Saved',len(checks),'passed cases',flush=True)
