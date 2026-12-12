"""Explicit local UI fixture; optional single-TV LAN scope, never calls upstream."""
import argparse, copy, json, time
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs
p=argparse.ArgumentParser();p.add_argument('--media',type=Path,required=True);p.add_argument('--portrait',type=Path,required=True);p.add_argument('--audio-only',type=Path);p.add_argument('--port',type=int,default=54212);p.add_argument('--bind',default='127.0.0.1');p.add_argument('--peer');a=p.parse_args()
ASSETS=Path(__file__).resolve().parents[1]/'assets'
TITLES=['装穷提亲，娶到全家嫌弃的她','穿进年代文，我成了团宠恶毒女配','荒岛上还摆高姿态','庄园保姆，成了全家白月光！']
ITEMS=[dict(series_id=str(8100000000000000000+i),title=TITLES[i%4]+f' {i+1}',intro='本地固定素材，用于界面和遥控交互检查。',episode_count=80,vid=f'fixture-{i}',score='8.6',cover=f'http://{a.bind}:{a.port}/media/cover-{i%4}.jpg',actors=[dict(id='actor-1',name='演员一')],playable=True) for i in range(96)]
LIB=[dict(drama=copy.deepcopy(d),last_played_at=time.time()-i*3600,favorite_at=time.time()-i*3600,liked_at=0,episode=4,position=32.4,duration=120,completed=False) for i,d in enumerate(ITEMS[:12])]
FILTERS=[dict(type=k,label=l,options=[dict(id=str(i),label=n) for i,n in enumerate(names)]) for k,l,names in [('genre','体裁',['全部','真人剧','漫剧']),('theme','主题',['全部','悬疑','宫斗','脑洞','青春','动作','喜剧','古言']),('plot','情节',['全部','系统','神豪','神医','重生','穿越','娱乐圈','甜宠']),('setting','背景',['全部','都市','校园','乡村','年代','职场','民国','架空']),('sort','排序',['全部','最新','最热门','最高收藏'])]]
RANKS=[dict(id=k,label=l,children=[dict(id=k+'-hot',label='热播榜',panels=[dict(type='rank_panel',label='类型',options=[dict(id='all',label='全部'),dict(id='real',label='真人剧'),dict(id='comic',label='漫剧')])]),dict(id=k+'-favorite',label='收藏榜')]) for k,l in [('all','总榜'),('male','男频榜'),('female','女频榜'),('comic','漫剧榜')]]
STATE={'logged':False,'phase':'','qr':{},'phone':'','fail_list':False,'fail_play':False,'empty':False,'suggest_delay':0, 'list_delay':0, 'list_shift':0,'request_log':[], 'detail_delay':0, 'inferred_lock':0, 'real_lock':0, 'episode_count':80, 'season_mode':'valid', 'fail_range':False, 'fail_full':False, 'audio_only':False,'audio_only_range':False, 'phone_session':'', 'phone_creates':0, 'phone_value':'', 'phone_id':0, 'phone_ready':False, 'phone_delay':0, 'proxy_media':False}
class Handler(BaseHTTPRequestHandler):
 def log_message(self,*args):pass
 def send(self,data,status=200):
  b=json.dumps({'ok':status<400,'data':data} if status<400 else {'ok':False,'message':data},ensure_ascii=False).encode();self.send_response(status);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(b)));self.end_headers()
  try:self.wfile.write(b)
  except (BrokenPipeError,ConnectionResetError):pass
 def account(self):return dict(logged_in=STATE['logged'],phase=STATE['phase'],phone=STATE['phone'],profile={'nickname':'界面测试用户'},qr_login_available=True,qr_login=STATE['qr'],sync={'state':'已同步'})
 def do_GET(self):
  u=urlsplit(self.path);q={k:v[0] for k,v in parse_qs(u.query).items()};path=u.path
  if path=='/__test/state':return self.send(STATE)
  if path.startswith('/api'):STATE['request_log'].append({'method':'GET','path':path,'query':q,'at':time.monotonic()})
  if path=='/api/v1/search/phone':
   if q.get('session')!=STATE['phone_session'] or not STATE['phone_session']:return self.send({'state':'expired'})
   STATE['phone_ready']=q.get('ready')=='1'
   if int(q.get('ack','0'))==STATE['phone_id']:STATE['phone_value']=''
   if STATE['phone_ready'] and STATE['phone_value']:return self.send({'state':'completed','id':STATE['phone_id'],'value':STATE['phone_value']})
   return self.send({'state':'waiting'})
  if path=='/api/v1/account':return self.send(self.account())
  if path=='/api/v1/library':
   if not STATE.get('sparse_history'):return self.send({'owner_id':'fixture','entries':LIB})
   entries=copy.deepcopy(LIB)
   for entry in entries:
    d=entry['drama'];vid=d.pop('vid',None)
    if vid:entry['video_id']=vid+f"-e{entry['episode']}"
   return self.send({'owner_id':'fixture','entries':entries})
  if path=='/api/v1/series/detail':
   if STATE.get('sparse_history') and q.get('series_id')==ITEMS[1]['series_id']:
    return self.send('目录暂不可用',503)
   time.sleep(STATE['detail_delay'])
   d=copy.deepcopy(next((d for d in ITEMS if d['series_id']==q.get('series_id')),ITEMS[0]));d['episode_count']=STATE['episode_count'];d['episodes']=[dict(index=i,video_id=d['vid']+f'-e{i}',locked=i in [STATE['real_lock'],STATE['inferred_lock']],locked_inferred=i==STATE['inferred_lock']) for i in range(1,d['episode_count']+1)];d['related']=ITEMS[4:8];STATE['request_log'].append({'method':'DETAIL_READY','path':path,'at':time.monotonic()});return self.send(d)
  if path=='/api/v1/play/info':
   time.sleep(STATE.get('play_delay',0))
   if STATE['fail_play']:return self.send('片源暂时不可用，请重试',503)
   portrait=int(q.get('series_id','0')[-1])%2;mode=q.get('mode','range');media='/media/'+('portrait' if portrait else 'landscape')+'.mp4'
   if STATE['proxy_media']:media='/minireel-proxy/media/'+('portrait' if portrait else 'landscape')+'.mp4'
   if STATE['audio_only']:media='/media/audio-only.m4a'
   elif mode=='range' and STATE['audio_only_range']:media='/minireel-proxy/media/audio-only.m4a'
   elif mode=='full' and STATE['fail_full']:media='/media/missing.mp4'
   elif mode=='range' and STATE['fail_range']:media='/minireel-proxy/media/failed.mp4'
   return self.send(dict(path=media,mode=mode,quality=q.get('quality') or '1080P',qualities=['720P','1080P'],video_width=1080 if portrait else 1920,video_height=1920 if portrait else 1080,video_codec='bytevc1'))
  if path=='/api/v1/series/seasons':
   rows=[dict(ITEMS[0],title='第一季',season_index=1),dict(ITEMS[1],title='第二季',season_index=2)] if q.get('series_id','').endswith('0') else []
   mode=STATE['season_mode']
   if mode=='none':rows=[]
   elif mode=='conflict':rows=rows+rows[1:]
   elif mode=='upcoming' and len(rows)>1:rows[1].update(upcoming=True,playable=False,reservation_id='fixture-reserve')
   return self.send({'items':rows})
  if path=='/api/v1/series/next-season':return self.send({'current_season':1})
  if path=='/api/v1/search/suggestions':
   time.sleep(STATE['suggest_delay']);return self.send({'items':[dict(name=q.get('q','')+x) for x in ['归来','之路','大小姐','全家','逆袭','传奇','重生','日记']]})
  if path=='/api/v1/search/discovery':return self.send({'guesses':[dict(title=x,query=x) for x in ['长生','重生','都市','归来']],'boards':[dict(id='drama',title='短剧热搜',items=[dict(position=i+1,title=x,query=x) for i,x in enumerate(TITLES)])]})
  if path=='/api/v1/comments':return self.send({'items':[dict(comment_id='comment-1',nickname='测试用户',text='剧情很有意思',liked=False,replies=2,own=True)],'has_more':False})
  if path=='/api/v1/replies':return self.send({'items':[dict(comment_id='reply-1',nickname='另一位观众',text='同感',liked=False)],'has_more':False})
  if path=='/api/v1/notifications':return self.send({'items':[dict(ITEMS[0],text='你追更的短剧已更新')]})
  if path=='/api/v1/actors/works':return self.send({'items':ITEMS[:8]})
  if path=='/api/v1/player/diagnostics':return self.send({'state':'fixture','source':'local','decoder':'system'})
  if path=='/api/v1/radar':
   rows=[dict(d,id=d['series_id'],rank=i+1,type=['real','comic','ai'][i%3],hot=100000-i*1000,d_hot=100-i,r_hot=.1,d_fav=50-i,d7_hot=700-i,delta=i%3-1,streak=3) for i,d in enumerate(ITEMS[:24])]
   return self.send({'ranks':{k:{'date':'2026-11-13','items':rows if k=='hot' else [d for d in rows if d['type']==k]} for k in ['hot','real','ai','comic']},'growth':{'date':'2026-11-13','items':rows}})
  if path=='/api/v1/number-input':return self.send({'state':'pending','session':'fixture-scan'})
  if path.startswith('/api'):
   if STATE['fail_list']:return self.send('列表加载失败，请重试',503)
   offset=int(q.get('offset','0'));shift=int(STATE['list_shift'])%len(ITEMS);ordered=ITEMS[shift:]+ITEMS[:shift]
   page_size=24
   if path=='/api/v1/lists/recommend':
    page_size=STATE.get('home_page_size',24); ordered=ordered[:STATE.get('home_limit',len(ordered))]
   next_offset=offset+page_size
   rows=[] if STATE['empty'] else ordered[offset:next_offset]
   if path=='/api/v1/lists/rank' and STATE.get('rank_cards'):
    rows=[dict(d, rank=offset+i+1, heat=f'热度 {892-i*17} 万', favorite_text=f'{max(1,82-i)} 万')
        for i,d in enumerate(rows)]
    if not offset and rows:
     rows[0]['title']='一部标题特别长的短剧：跨过时间之后，我们在这里再次相逢，这次不再迟到'
    if not offset and len(rows)>2:
     rows[2].update(cover='',score='',heat='',favorite_text='',episode_count=0)
   time.sleep(STATE['list_delay'])
   result={'items':rows,'filters':FILTERS,'ranks':RANKS,'has_more':next_offset<len(ordered) and bool(rows),'next_offset':next_offset,'dates':[dict(id=f'2026-11-{i}',label=f'11月{i}日') for i in range(10,17)]}
   if STATE.get('list_padding'): result['_test_padding']='.'*min(65536,int(STATE['list_padding']))
   return self.send(result)
  if path.startswith('/media/cover-'):f=ASSETS/Path(path).name
  elif path=='/media/portrait.mp4':f=a.portrait
  elif path in ['/media/landscape.mp4','/minireel-proxy/media/landscape.mp4']:f=a.media
  elif path=='/minireel-proxy/media/portrait.mp4':f=a.portrait
  elif path in ('/media/audio-only.m4a','/minireel-proxy/media/audio-only.m4a') and a.audio_only:f=a.audio_only
  else:return self.send('不存在',404)
  if not f.is_file():return self.send('素材缺失',404)
  start=0;end=f.stat().st_size-1;partial='Range' in self.headers
  if partial:
   r=self.headers['Range'].split('=')[-1].split('-');start=int(r[0] or 0);end=min(int(r[1]) if r[1] else end,end)
  if start>end:return self.send('范围错误',416)
  self.send_response(206 if partial else 200);self.send_header('Accept-Ranges','bytes');self.send_header('Content-Type','video/mp4' if f.suffix=='.mp4' else 'audio/mp4' if f.suffix=='.m4a' else 'image/jpeg');self.send_header('Content-Length',str(end-start+1))
  if partial:self.send_header('Content-Range',f'bytes {start}-{end}/{f.stat().st_size}')
  self.end_headers()
  try:
   with f.open('rb') as src:
    src.seek(start);left=end-start+1
    while left>0:
     b=src.read(min(left,131072));self.wfile.write(b);left-=len(b)
  except (BrokenPipeError,ConnectionResetError):pass
 def do_POST(self):
  body=json.loads(self.rfile.read(int(self.headers.get('Content-Length',0))) or '{}');path=urlsplit(self.path).path
  if path=='/__test/control':STATE.update(body);return self.send({'accepted':True})
  STATE['request_log'].append({'method':'POST','path':path,'body':body})
  if path.startswith('/api/v1/account/'):
   action=path[len('/api/v1/account/'):]
   if action=='login':STATE.update(logged=True,phase='',phone=body.get('phone',''))
   elif action=='logout':STATE['logged']=False
   elif action=='send-code':STATE['phase']='code'
   elif action=='qr/start':STATE['qr']={'id':'qr-fixture','state':'pending','image':''}
   elif action=='qr/cancel':STATE['qr']={}
   return self.send(self.account())
  if path=='/api/v1/library':
   action=body.get('action');d=body.get('drama',{});entry=next((x for x in LIB if x['drama']['series_id']==d.get('series_id')),None)
   if action in ['progress','favorite','like']:
    if entry is None:entry={'drama':d};LIB.append(entry)
    if action=='progress':entry.update({k:v for k,v in body.items() if k not in ['action','owner_id']});entry['last_played_at']=time.time()
    else:entry[{'favorite':'favorite_at','like':'liked_at'}[action]]=time.time() if body.get('value') else 0
   elif action in ['remove','clear']:
    field={'history':'last_played_at','favorites':'favorite_at','likes':'liked_at'}.get(body.get('kind'),'favorite_at')
    for x in LIB:
     if action=='clear' or x['drama']['series_id']==body.get('series_id'):x[field]=0
   return self.send({'owner_id':'fixture','entries':LIB})
  if path=='/api/v1/search/phone':
   time.sleep(STATE['phone_delay']);STATE['phone_creates']+=1;session='fixture-phone-'+str(STATE['phone_creates']);STATE.update(phone_session=session,phone_value='',phone_id=0)
   return self.send({'session':session,'state':'waiting','qr':'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAARgAAAEYAQMAAAC9QHvPAAAABlBMVEX///8AAABVwtN+AAABsklEQVR42uyZMa7zIBCEB7lwyRE4CkfDR/NRfARKCov5tYtD4iS/nl7xGtgpIhl91YqdHTYwmUymP5KjKocj7nEDKrCcazvcR2dO+fW5fSW46niuRT6CMcIsZPFXDRMcK7AWTx7TMEDUI0GM+cYgkgTb/THmrb/CEcmt1/BrDw7H3Lw3obr6gz/PxbwqbiBrq+r/NBLjzqUAnkfgrs3j9AJl+Ft/zcuQZWX2cl0iNzrq/clA4OgMFhbNJIHqLY485ci/+OrUTHNar06SNvUU8ZZ8b7F5mYVllVyn7bU9++tlNg3NXNUQ7+395UljoK+/InP4iNwTUaXBoBcoTMDgslpySxrZPjQzg6W0+K55nq55S/avNRyXobqonCS2ANuMlsZcuaVoZtO5XNEzbTCmzWWpmfaX5LoqKXf9mN0jMo4nHpltTzqXl8frz5in5KTPZW2vW6Ydkul7gPbUu7xXl0bGfO6fqfv560KNz1z7w9Dq8+id7L/sGCdndhnM8t55e+sZ45vTKqLBxd//2xqV6f0VZe5UDXHlbcc4McPnFI59V4DbHmlUxmQymX6jfwEAAP//tpGvzhOGnFAAAAAASUVORK5CYII='})
  if path=='/api/v1/number-input':return self.send({'session':'fixture-scan','qr':''})
  return self.send({'accepted':True})
 def do_DELETE(self):
  u=urlsplit(self.path);q=parse_qs(u.query)
  STATE['request_log'].append({'method':'DELETE','path':u.path,'query':q})
  if u.path=='/api/v1/search/phone' and q.get('session',[''])[0]==STATE['phone_session']:STATE.update(phone_session='',phone_value='',phone_ready=False)
  return self.send({'state':'closed'})
class FixtureServer(ThreadingHTTPServer):
 def verify_request(self,request,address):return address[0] in {'127.0.0.1',a.bind,a.peer}
if a.bind!='127.0.0.1' and not a.peer:raise SystemExit('LAN fixture requires --peer for the intended TV')
print('Explicit local UI fixture ready',flush=True);FixtureServer((a.bind,a.port),Handler).serve_forever()
