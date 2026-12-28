// SPDX-License-Identifier: GPL-3.0-only
const $ = id => document.getElementById(id);
const stageNames = {rules:'规则更新',catalog:'剧集目录',registration:'设备身份',model:'获取播放源',media:'打开视频',read:'读取视频片段'};
const steps = [['catalog','剧集目录','发现剧集与分集'],['registration','设备身份','验证注册与身份获取'],['model','获取播放源','解析分集播放信息'],['media','打开视频','连接视频源'],['read','读取视频片段','验证返回的视频数据']];
const stateLabels = {healthy:'可用',degraded:'部分异常',down:'不可用',unknown:'无法判定'};
const deliveryLabels = {disabled:'未开启推送',not_configured:'未配置',pending:'等待推送',sending:'正在推送',delivered:'已推送',sent:'已推送',failed:'推送失败',retrying:'等待重试',retry_pending:'等待重试',skipped:'未推送',cancelled:'已取消推送'};
const runLabels = {running:'检查中',completed:'检查完成',cancelled:'已停止',interrupted:'检查中断',failed:'检查未完成'};
const opened = new Set();
let snapshot, timer, busy=false, connected=false, lastDeliveryRun, webhookDirty=false;
const element = (tag,text,className) => {const el=document.createElement(tag); if(text!==undefined)el.textContent=text;if(className)el.className=className;return el;};
const date = (ms,short=false) => ms ? new Date(ms).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',year:short?undefined:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false}) : '—';
const dayKey = ms => new Date(ms+8*3600000).toISOString().slice(0,10);
const runs = () => [snapshot?.active,...(snapshot?.history||[])].filter(Boolean).sort((a,b)=>b.started_ms-a.started_ms);
const latest = () => runs().find(run=>run.status!=='running');
function notice(message,error=false){$('notice').textContent=message;$('notice').hidden=!message;$('notice').classList.toggle('error',error);}
function runState(run){if(!run || run.status!=='completed')return 'unknown';if(!run.rules_verified)return 'unknown';const {passed=0,failed=0}=run.summary||{};return failed ? passed?'degraded':'down' : passed?'healthy':'unknown';}
function badge(text,state){return element('span',text,`badge ${state}`);}
function deliveryText(delivery){if(!delivery)return '尚无推送记录';return (deliveryLabels[delivery.state]||'尚未推送')+(delivery.next_retry_ms?`，${date(delivery.next_retry_ms,true)} 重试`:'');}
async function api(path,options={}) {
 const controller=new AbortController(), timeout=setTimeout(()=>controller.abort(),45000);
 try{const response=await fetch(path,{...options,signal:controller.signal,headers:{'Content-Type':'application/json',...options.headers}});const data=await response.json();if(!response.ok)throw new Error(data.error||'请求未完成，请重试');return data;}finally{clearTimeout(timeout);}
}
function renderChain(run) {
 const container=$('chain');container.replaceChildren();
 for(const [key,label,description] of steps){
  const checks=key==='registration'&&run?.registration_check?[run.registration_check]:(run?.rows||[]).flatMap(row=>row.stages?.length?row.stages:(row.stage?[{stage:row.stage,status:row.status}]:[])).filter(step=>step.stage===key);
  const passed=checks.filter(step=>step.status==='passed').length, failed=checks.filter(step=>step.status==='failed').length;
  const state=failed?'down':passed?'healthy':'unknown';
  const row=element('div',undefined,'chain-row'),info=element('div',undefined,'step-info');
  info.append(element('strong',label),element('p',key==='registration'&&run?.registration_check?`本轮新身份注册${failed?'失败':'通过'} · ${run.registration_check.duration_ms} ms`:checks.length?`${passed} 项通过${failed?`，${failed} 项失败`:''}`:description));
  row.append(element('span',state==='healthy'?'✓':state==='down'?'!':'−','step-icon'),info,badge(checks.length?(failed?'异常':'可用'):'未检查',state));container.append(row);
 }
 $('coverage').textContent=run?`${run.series_ids?.length||0} 部剧集 · ${run.summary?.passed||0} 项通过`:'等待首次检查';
}
function renderCalendar(){
 const today=dayKey(Date.now()),base=Date.parse(`${today}T00:00:00+08:00`),container=$('calendar');container.replaceChildren();let days=0,badDays=0,unknownDays=0;
 for(let i=29;i>=0;i--){const key=dayKey(base-i*86400000),daily=(snapshot.history||[]).filter(run=>dayKey(run.started_ms)===key),states=daily.map(runState);const state=states.includes('down')?'down':states.includes('degraded')?'degraded':states.includes('unknown')?'unknown':states.includes('healthy')?'healthy':'unrecorded';if(daily.length)days++;if(state==='down'||state==='degraded')badDays++;if(state==='unknown')unknownDays++;
 const bar=element('div',undefined,`day ${state}`);bar.title=`${key}：${daily.length?`${daily.length} 次检查，${stateLabels[state]}`:'无检查记录'}`;bar.setAttribute('role','img');bar.setAttribute('aria-label',bar.title);container.append(bar);}
 $('calendar-start').textContent=dayKey(base-29*86400000).slice(5).replace('-','/');$('calendar-summary').textContent=days?`已记录 ${days} 天，${badDays} 天取流异常${unknownDays?`，${unknownDays} 天无法判定`:''}。灰色日期没有检查记录。`:'尚未积累检查记录；每日检查完成后会自动更新。';
}
function download(run){const url=URL.createObjectURL(new Blob([JSON.stringify(run,null,2)],{type:'application/json'})),a=element('a');a.href=url;a.download=`hongguo-availability-${run.started_ms}.json`;a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);}
function renderHistory(){
 const list=runs(),container=$('history');container.replaceChildren();$('history-empty').hidden=Boolean(list.length);
 for(const run of list){const state=runState(run),item=element('details',undefined,'history-item'),summary=element('summary'),info=element('div',undefined,'history-detail');item.open=opened.has(run.id);item.addEventListener('toggle',()=>{if(item.isConnected){if(item.open)opened.add(run.id);else opened.delete(run.id);}});
 info.append(element('p',run.status==='running'?'正在同步规则并检查取流…':`${run.summary?.passed||0} 项通过，${run.summary?.failed||0} 项失败`),element('p',`${run.trigger==='scheduled'?'每日检查':'手动检查'} · ${deliveryText(run.delivery)}`,'muted'));
 summary.append(element('span',date(run.started_ms,true),'history-time'),info,badge(run.status==='completed'?stateLabels[state]:(runLabels[run.status]||'未知'),state));item.append(summary);
 const body=element('div',undefined,'history-body'),tools=element('div',undefined,'history-tools'),exportButton=element('button','导出报告','quiet');exportButton.type='button';exportButton.addEventListener('click',()=>download(run));tools.append(element('p',run.rules_verified?`已验证 GitHub 规则 ${run.rule_revision}`:'本次尚未验证 GitHub 最新规则'),exportButton);body.append(tools);
 if(run.registration_check)body.append(element('p',`本轮新身份注册：${run.registration_check.status==='passed'?'通过':'失败'} · ${run.registration_check.duration_ms} ms`,'hint'));
 if(['failed','retrying'].includes(run.delivery?.state)&&snapshot.settings.webhook?.enabled){const retry=element('button','重试这次推送','text-button');retry.type='button';retry.disabled=busy;retry.addEventListener('click',()=>action(retry,async()=>{await api('api/health/webhook/retry',{method:'POST',body:JSON.stringify({run_id:run.id})});await refresh();}));body.append(retry);}
 if(run.delivery?.error)body.append(element('p',`推送：${run.delivery.error}`,'hint error-text'));
 for(const row of run.rows||[]){const sample=element('div',undefined,'sample'),content=element('div');content.append(element('p',`${row.title||row.series_id||stageNames[row.stage]||'目录抽样'}${row.episode_id?` · 第 ${row.episode_number??'?'} 集`:''}`));content.append(element('small',row.error||`${stageNames[row.stage]||row.stage}通过${row.quality?` · ${row.quality}p`:''}${row.bytes_read?` · 读取 ${Math.round(row.bytes_read/1024)} KiB`:''} · ${row.duration_ms} ms`));
 if(row.stages?.length){const details=element('details');details.append(element('summary','检查过程'));for(const step of row.stages)details.append(element('p',`${stageNames[step.stage]||step.stage}：${step.status==='passed'?'通过':'失败'}${step.duration_ms!==undefined?`，${step.duration_ms} ms`:''}${step.error?`，${step.error}`:''}`));content.append(details);}sample.append(content,badge(row.status==='passed'?'通过':'失败',row.status==='passed'?'healthy':'down'));body.append(sample);}
 if(!run.rows?.length)body.append(element('p',run.status==='running'?'检查正在执行，请稍候。':'没有完成的剧集检查。','hint'));item.append(body);container.append(item);
 }
}
function render(){if(!snapshot)return;const run=latest(),active=snapshot.active?.status==='running',available=snapshot.availability||{},old=Boolean(available.checked_ms&&Date.now()-available.checked_ms>26*3600000);let state=available.status||runState(run);if(old||!connected)state='unknown';
 $('status-ring').className=`status-ring ${state}`;$('status-title').textContent=!connected?'检查服务连接中断':active?'正在检查源的可用性':old?'检查结果已过期':({healthy:'当前抽样取流正常',degraded:'部分取流环节异常',down:'当前检查不可用',unknown:run?'暂时无法判定可用性':'等待首次可用性检查'}[state]||'等待检查');
 $('status-description').textContent=!connected?'暂时无法获取最新状态，请确认服务正在运行。':active?'正在使用 GitHub 最新规则检查，完成后会更新状态并推送结果。':old?'最近结果已超过 26 小时，请检查每日计划或立即运行一次。':available.reason||(state==='healthy'?'最近一次检查的剧集样本均成功读取视频。':'完成检查后，可在这里查看源是否可用及异常环节。');
 $('checked-at').textContent=run?`最近检查 ${date(run.finished_ms||run.started_ms)}${run.rule_revision?` · 规则 ${run.rule_revision}`:''}`:'尚无检查记录';
 $('run').disabled=busy||active||!connected;$('cancel').hidden=!active;$('cancel').disabled=busy;
 $('schedule-value').textContent=snapshot.settings.enabled?`每天 ${snapshot.settings.daily_time}（北京时间）`:'每日检查已暂停';$('next').textContent=snapshot.settings.enabled?`下次 ${date(snapshot.next_run_ms)}`:'在检查设置中开启';
 const webhook=snapshot.settings.webhook||{};$('webhook-state').textContent=webhook.error?'Webhook 配置异常':webhook.enabled?(webhook.configured?'Webhook 已开启':'等待填写 Webhook'):'Webhook 未开启';
 lastDeliveryRun=run?.delivery&&['failed','retrying','retry_pending'].includes(run.delivery.state)?run:null;$('delivery-state').textContent=webhook.error|| (webhook.configured?(run?deliveryText(run.delivery):'下一次检查完成后推送结果'):'在检查设置中添加推送地址');$('retry').hidden=!lastDeliveryRun||!webhook.enabled;$('retry').disabled=busy;
 $('rules').textContent=active?'正在获取本轮最新规则':run?.rules_verified?`最近验证版本 ${run.rule_revision}`:run?'最近检查未验证成功，请展开记录':'每次检查前自动同步并验证';
 $('test-state').textContent=snapshot.last_webhook_test?`最近测试：${deliveryText(snapshot.last_webhook_test)}${snapshot.last_webhook_test.error?'，'+snapshot.last_webhook_test.error:''}`:'';$('storage-error').hidden=!snapshot.storage_error;$('storage-error').textContent=snapshot.storage_error||'';renderChain(snapshot.active||run);renderCalendar();renderHistory();
}
async function refresh(){clearTimeout(timer);try{snapshot=await api('api/health');connected=true;$('connection').textContent='服务已连接';}catch(error){connected=false;$('connection').textContent='连接中断';if(!snapshot)notice('无法连接检查服务，请稍后重试。',true);}render();if(!document.hidden)timer=setTimeout(refresh,snapshot?.active?2000:15000);}
function fillSettings(){webhookDirty=false;const settings=snapshot.settings,webhook=settings.webhook||{};$('enabled').checked=settings.enabled;$('daily-time').value=settings.daily_time||'09:00';$('series').value=(settings.series_ids||[]).join('\n');$('webhook-enabled').checked=webhook.enabled;$('webhook-format').value=webhook.format||'generic';$('webhook-url').value='';$('webhook-headers').value='';$('webhook-remove').checked=false;$('webhook-saved').textContent=webhook.configured?'已有保存的地址。留空保留，填写新地址替换。':'尚未保存推送地址';$('saved-headers').textContent=`${webhook.header_names?.length?`已保存请求头：${webhook.header_names.join('、')}。`:''}留空保留；输入 {} 清空。`;$('test-webhook').disabled=!webhook.configured||busy;}
function getIds(){const ids=[...new Set($('series').value.trim().split(/[\s,，;；]+/).filter(Boolean))];if(ids.length>5||ids.some(id=>!/^\d{1,30}$/.test(id)))throw new Error('请输入最多 5 个有效的数字剧集编号');return ids;}
async function action(button,fn,inSettings=false){if(busy)return;busy=true;button.disabled=true;if(inSettings){$('settings-message').textContent='';$('settings-message').classList.remove('error-text');}else notice('');try{await fn();}catch(error){const message=error.name==='AbortError'?'请求超时，请检查服务后重试。':error.message;if(inSettings){$('settings-message').textContent=message;$('settings-message').classList.add('error-text');}else notice(message,true);}finally{busy=false;button.disabled=false;if(snapshot)$('test-webhook').disabled=webhookDirty||!snapshot.settings.webhook?.configured;render();}}
$('run').addEventListener('click',()=>action($('run'),async()=>{await api('api/health/runs',{method:'POST',body:JSON.stringify({series_ids:snapshot.settings.series_ids})});await refresh();}));
$('cancel').addEventListener('click',()=>action($('cancel'),async()=>{await api('api/health/runs',{method:'DELETE'});await refresh();}));
$('open-settings').addEventListener('click',()=>{if(!snapshot){notice('请等待检查服务连接成功。',true);return;}fillSettings();$('settings-message').textContent='';$('settings-dialog').showModal();});$('close-settings').addEventListener('click',()=>$('settings-dialog').close());
$('settings-form').addEventListener('submit',event=>{event.preventDefault();action($('save'),async()=>{const webhook={enabled:$('webhook-enabled').checked,format:$('webhook-format').value};if($('webhook-remove').checked)webhook.remove=true;else{if($('webhook-url').value.trim())webhook.url=$('webhook-url').value.trim();if($('webhook-headers').value.trim()){try{webhook.headers=JSON.parse($('webhook-headers').value);}catch{throw new Error('请求头必须是 JSON 对象');}if(!webhook.headers||Array.isArray(webhook.headers)||typeof webhook.headers!=='object'||Object.values(webhook.headers).some(value=>typeof value!=='string'))throw new Error('请求头应为名称和字符串值组成的 JSON 对象');}}
 snapshot=await api('api/health/settings',{method:'POST',body:JSON.stringify({enabled:$('enabled').checked,daily_time:$('daily-time').value,series_ids:getIds(),webhook})});fillSettings();$('settings-message').textContent='设置已保存';await refresh();},true);});
for(const id of ['webhook-enabled','webhook-url','webhook-format','webhook-headers','webhook-remove'])$(id).addEventListener('input',()=>{webhookDirty=true;$('test-webhook').disabled=true;});
$('test-webhook').addEventListener('click',()=>action($('test-webhook'),async()=>{const delivery=await api('api/health/webhook/test',{method:'POST',body:'{}'});const result=delivery.delivery||delivery;if(!['delivered','sent'].includes(result.state))throw new Error(result.error||'测试通知未发送成功，请检查推送地址和格式');$('settings-message').textContent='测试通知已发送';await refresh();},true));
$('retry').addEventListener('click',()=>action($('retry'),async()=>{if(!lastDeliveryRun)return;await api('api/health/webhook/retry',{method:'POST',body:JSON.stringify({run_id:lastDeliveryRun.id})});await refresh();notice('已重试推送，请查看推送状态');}));
api('api/app').then(app=>{$('runtime').textContent=app.monitor?'NAS 常驻监测服务':'红果短剧可用性监测';}).catch(()=>{});
document.addEventListener('visibilitychange',()=>{if(document.hidden)clearTimeout(timer);else refresh();});window.addEventListener('pagehide',()=>clearTimeout(timer));refresh();
