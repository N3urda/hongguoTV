"""Qt UI integration with the explicit local fixture. No discovery or TV calls."""
import argparse,json,time,urllib.request,urllib.parse,base64,http.client
from pathlib import Path
p=argparse.ArgumentParser();p.add_argument('--url',default='http://127.0.0.1:54213/');p.add_argument('--fixture',default='http://127.0.0.1:54212/');p.add_argument('--output',type=Path,required=True);a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True);checks=[]
def get(path='state?brief=true&features=true'):
 return json.load(urllib.request.urlopen(a.url+path,timeout=15))
def act(k,v):return get('action?'+urllib.parse.urlencode(dict(name=k,value=str(v),brief='true')))
def fixture(data=None):
 if data is None:return json.load(urllib.request.urlopen(a.fixture+'__test/state'))['data']
 req=urllib.request.Request(a.fixture+'__test/control',json.dumps(data).encode(),{'Content-Type':'application/json'})
 return json.load(urllib.request.urlopen(req))
def wait(fn,timeout=15):
 end=time.monotonic()+timeout;s={}
 while time.monotonic()<end:
  try:s=get()
  except (OSError,http.client.HTTPException):time.sleep(.1);continue
  if fn(s):return s
  time.sleep(.06)
 raise AssertionError({k:s.get(k) for k in ['section','focusedId','modalTitle','modalDepth','mediaError','featureState']})
def check(label,fn):s=wait(fn);checks.append(label);print('PASS',label,flush=True);return s
def click(id):
 def focused(s):
  if s['focusedId']!=id:act('focus',id);return False
  return True
 wait(focused);get('key?code=16777221&brief=true')
def back():get('key?code=16777216&brief=true');time.sleep(.25)
def section(id):act('section',id);wait(lambda s:s['section']==id and not s['loading'])
def shot(name):
 s=get('screenshot?full=true');(a.output/(name+'.png')).write_bytes(base64.b64decode(s.pop('png')))
try:
 s=wait(lambda s:s.get('ready') and s.get('playingId'));assert s['playingId'].startswith('810000000000000'),'fixture required'
 act('activate','');act('animations','false');section('settings')
 shot('settings')
 act('locale','zh-TW');check('Dynamic Chinese text uses the offline content dictionary',lambda s:s['featureState']['translated']=='電腦滑鼠軟體腳踏車');shot('settings-traditional');act('locale','zh-CN')
 section('browse');back();click('search-scan');check('Phone search opens a reusable QR entry',lambda s:s['modalTitle']=='手机找剧' and s['featureState']['phoneActive']);shot('phone')
 back();check('Closing QR keeps phone input available',lambda s:s['modalDepth']==0 and s['featureState']['phoneActive']);time.sleep(1)
 fixture({'phone_value':'长生','phone_id':1});check('First phone keyword reaches the search page',lambda s:get('state')['searchQuery']=='长生')
 fixture({'phone_value':'重生','phone_id':2});check('Second keyword works without rescanning',lambda s:get('state')['searchQuery']=='重生')
 section('rank');check('Leaving search retires the phone session',lambda s:not s['featureState']['phoneActive']);section('browse');check('Returning renews the reusable phone entry',lambda s:s['featureState']['phoneActive'])
 fixture({'phone_delay':1});section('rank');section('browse');section('home');time.sleep(1.5);check('Late creation cannot reopen QR on another page',lambda s:s['section']=='home' and not s['featureState']['phoneActive'] and s['modalDepth']==0);fixture({'phone_delay':0})
 fixture({'proxy_media':True});click('home-card-1');wait(lambda s:s['opened'] and s['decodedFrames']>5 and not s['mediaLoading']);get('control?testSeek=8000');wait(lambda s:get('state')['videoPosition']>=7500);click('player-center');wait(lambda s:get('state')['playbackState']==2);before=get('state')['videoPosition'];gen=get()['mediaGeneration'];act('pauseAge',31000);click('player-center')
 check('Long pause resumes through one fresh source resolution',lambda s:s['mediaGeneration']==gen+1 and not s['mediaLoading'] and s['featureState']['mediaMode']=='full');check('Refreshed source restores the paused position',lambda s:get('state')['videoPosition']>=before-1000 and s['decodedFrames']>5)
finally:
 (a.output/'results.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2))
