"""Deep catalog route changes reset the old spring; explicit fixture only."""
import argparse,json,time,urllib.request,urllib.parse
from pathlib import Path
parser=argparse.ArgumentParser(__doc__)
parser.add_argument('--url',default='http://127.0.0.1:54213/')
parser.add_argument('--output',type=Path,required=True)
args=parser.parse_args()
B=args.url.rstrip('/')+'/'
def g(p='state',brief=True):
 if brief and not p.startswith('metrics'):p+=('&' if '?' in p else '?')+'brief=true'
 return json.load(urllib.request.urlopen(B+p,timeout=15))
def a(n,v):return g('action?'+urllib.parse.urlencode(dict(name=n,value=str(v))))
def key(k):return g('key?code='+str(k))
def wait(f):
 end=time.monotonic()+35
 while time.monotonic()<end:
  s=g()
  if f(s):return s
  time.sleep(.02)
 raise AssertionError({k:s.get(k) for k in ['section','focusedId','itemCount','loading','catalogRenderedOffset']})
s=wait(lambda s:s['ready'] and s['menuWarmComplete'])
assert str(s['playingId']).startswith('810000000000000'), 'Explicit fixture required'
while g()['opened'] or g()['modalDepth']:key(16777216);time.sleep(.4)
checks=[]
try:
 for target in ['latest','rank']:
  a('search','fixture-scrolled')
  wait(lambda s:s['section']=='browse' and not s['loading'])
  for index in [12,36,60]:
   a('focus','catalog-card-'+str(index))
   wait(lambda s:s['itemCount']>=min(96,index+36))
  wait(lambda s:s['focusedId']=='catalog-card-60' and s['catalogRenderedOffset']>2500)
  checks.append('Within-page focus scroll reaches deep card')
  a('focus','side-'+target);time.sleep(.5)
  key(16777221)
  # Check rendered position independently of readiness/focus handoff.
  s=wait(lambda s:s['section']==target)
  assert abs(s['catalogRenderedOffset'])<=1, s['catalogRenderedOffset']
  wait(lambda s:s['section']==target and not s['loading'] and s['focusedId']=='catalog-card-0')
  time.sleep(.4)
  assert abs(g()['catalogRenderedOffset'])<=1
  checks.append('New route stays at top: '+target)
 print('PASS',len(checks),'catalog scroll-reset checks',flush=True)
finally:
 args.output.parent.mkdir(parents=True,exist_ok=True)
 args.output.write_text(json.dumps(checks,indent=2))
