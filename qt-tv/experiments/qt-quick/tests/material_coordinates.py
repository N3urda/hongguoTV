"""Fixture-only screen-space material alignment, including live focus/menu scales.

Uses an explicitly running probe; never installs or discovers devices.
"""
import argparse,json,time,urllib.request,urllib.parse,math
from pathlib import Path
p=argparse.ArgumentParser(__doc__);p.add_argument('--url',default='http://127.0.0.1:54213/');p.add_argument('--output',type=Path,required=True);a=p.parse_args();checks=[];samples=[];autoplay_changed=False
def g(path='state?brief=true'):
 return json.load(urllib.request.urlopen(a.url.rstrip('/')+'/'+path,timeout=15))
def act(name,value):return g('action?'+urllib.parse.urlencode(dict(name=name,value=value,brief='true')))
def wait(test,timeout=25):
 end=time.monotonic()+timeout
 while time.monotonic()<end:
  try:s=g()
  except OSError:
   time.sleep(.025);continue
  if not s['window_active']:
   act('activate','');time.sleep(.025);continue
  if test(s):return s
  time.sleep(.025)
 raise AssertionError({k:s.get(k) for k in ['section','focusedId','opened','modalDepth','window_active']})
def mapped():
 s=g('state?brief=true&materialMaps=true');rows=s['material_maps'];assert rows
 for r in rows:
  for got,want in [('origin','expectedOrigin'),('xAxis','expectedX'),('yAxis','expectedY')]:
   assert math.hypot(r[got]['x']-r[want]['x'],r[got]['y']-r[want]['y'])<.003,(r,got)
 samples.append(dict(at=s['snapshot_ms'],focused=s['focusedId'],rows=rows));return s,rows
def find(rows,id):return next(r for r in rows if r['id']==id)
try:
 wait(lambda s:'ready' in s);act('activate','');s=wait(lambda s:s['ready'] and bool(s['playingId']));assert str(s['playingId']).startswith('810000000000000'),'Explicit fixture required'
 while g()['modalDepth'] or g()['opened']:act('key',16777216);time.sleep(.25)
 wait(lambda s:s['progress']==0);act('mode',1);act('animations','true');act('section','home');wait(lambda s:not s['loading'] and s['section']=='home');act('focus','home-top-3')
 wait(lambda s:not s['sharedSpringTicking'] and s['menuWarmComplete']);_,rows=mapped()
 for id in ['home-mute','home-autoplay']:
  r=find(rows,id);assert r['xAxis']['x']>100 and r['origin']['x']>100
 checks.append('Home mute/autoplay use their settled canvas positions')
 for id in ['home-mute','home-autoplay']:
  act('focus',id);end=time.monotonic()+3;expanded=False
  while time.monotonic()<end:
   _,rows=mapped();r=find(rows,id)
   if r['xAxis']['x']>r['itemSize']['x']+1:expanded=True;break
   time.sleep(.02)
  assert expanded,id
 checks.append('Focus scale updates both origin and extent without stale UVs')
 _,rows=mapped();original_width=find(rows,'home-autoplay')['itemSize']['x'];act('focus','home-autoplay');act('key',16777221);autoplay_changed=True
 _,rows=mapped();assert find(rows,'home-autoplay')['itemSize']['x']!=original_width
 act('key',16777221);autoplay_changed=False
 _,rows=mapped();assert find(rows,'home-autoplay')['itemSize']['x']==original_width
 checks.append('Autoplay label/width changes keep the material extent aligned')
 act('focus','home-top-3');wait(lambda s:not s['sharedSpringTicking']);_,before=mapped();time.sleep(.2);_,after=mapped()
 for id in ['home-mute','home-autoplay']:assert find(before,id)['revision']==find(after,id)['revision']
 checks.append('Static home geometry does not publish mapping changes')
 act('focus','home-card-0');act('key',16777221);wait(lambda s:s['opened'] and s['progress']==1 and not s['mediaLoading']);act('focus','player-track');_,rows=mapped();r=find(rows,'player-center')
 center={axis:r['origin'][axis]+(r['xAxis'][axis]+r['yAxis'][axis])/2 for axis in ['x','y']}
 assert abs(center['x']/r['sceneSize']['x']-.5)<1e-5 and abs(center['y']/r['sceneSize']['y']-.5)<1e-5,r
 checks.append('Centered playback control samples the actual canvas center')
 act('activate','');act('focus','player-speed');g('key?code=16777221&brief=true');end=time.monotonic()+2;partial=False;modal_samples=0
 while time.monotonic()<end:
  s,rows=mapped();panel=[r for r in rows if r['scope']=='modal-1' and not r['id']]
  for r in panel:
   modal_samples+=1;extent=math.hypot(r['xAxis']['x'],r['xAxis']['y']);partial |= extent<r['itemSize']['x']*.95
  if s['modalDepth']==1 and not s['sharedSpringTicking']:break
  time.sleep(.015)
 assert partial and modal_samples>=2,(partial,modal_samples)
 checks.append('Opening menu follows the animated corner scale, not its final-size rectangle')
 g('key?code=16777216&brief=true');end=time.monotonic()+2;closing_samples=0
 while time.monotonic()<end:
  s,rows=mapped();closing_samples+=sum(r['scope']=='modal-1' and not r['id'] for r in rows)
  if not s['modalDepth']:break
  time.sleep(.015)
 assert not s['modalDepth'] and closing_samples>0
 checks.append('Closing/reused menu samples remain aligned until dismissal')
 print('PASS',len(checks),'material coordinate checks')
finally:
 if autoplay_changed:
  act('section','home');act('focus','home-autoplay');act('key',16777221)
 a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(dict(checks=checks,samples=samples),indent=2))
