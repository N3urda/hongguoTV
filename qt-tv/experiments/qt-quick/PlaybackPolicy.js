// Pure policy shared by the Qt UI and deterministic regression tests.
function stalePause(pausedAt, now, source, pausedGeneration, generation) {
    return pausedAt > 0 && now - pausedAt >= 30000 && pausedGeneration === generation && source.indexOf('/minireel-proxy/media/') >= 0;
}
function memoryKey(item, quality, engine, decodeMode) {
    return [String(item.series_id || ''), String(quality || ''), engine, decodeMode].join(':');
}
function remembered(rows, key, now) {
    const row = rows[key];
    return !!row && row.at <= now && now-row.at < 7*24*60*60*1000;
}
function remember(rows, key, info, now) {
    const copy=Object.assign({}, rows);
    copy[key]={at:now,codec:String(info.video_codec||''),width:Number(info.video_width)||0,height:Number(info.video_height)||0};
    return Object.keys(copy).filter(k=>remembered(copy,k,now)).sort((a,b)=>copy[b].at-copy[a].at).slice(0,64).reduce((out,k)=>{out[k]=copy[k];return out;},{});
}
