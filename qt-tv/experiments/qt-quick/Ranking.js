.pragma library

function clean(value) {
    return value === undefined || value === null ? "" : String(value).trim();
}
function position(item, index) {
    const supplied = Number(item.rank);
    return Number.isInteger(supplied) && supplied > 0 ? supplied : index + 1;
}
function primary(item) {
    if (item.actor_id) return { kind: "actor", label: "作品" };
    if (item.upcoming && item.reservation_id)
        return { kind: "reserve", label: item.reserved ? "取消预约" : "预约" };
    if (item.upcoming || item.playable === false)
        return { kind: "detail", label: "详情" };
    return { kind: "play", label: "播放" };
}
function metric(item, board) {
    const heat = clean(item.heat), saves = clean(item.favorite_text), likes = clean(item.like_text);
    function label(value, name, includes) {
        return value ? (includes.test(value) ? value : name + " " + value) : "";
    }
    if (clean(board).includes("收藏")) return label(saves, "收藏", /收藏/);
    if (clean(board).includes("点赞")) return label(likes, "点赞", /赞/);
    return label(heat, "热度", /热/) || label(saves, "收藏", /收藏/) || label(likes, "点赞", /赞/);
}
function metadata(item) {
    const values = [];
    const episodes = Number(item.episode_count), score = clean(item.score);
    if (item.upcoming) values.push(clean(item.publish_text) || "待上线");
    else if (episodes > 0 && Number.isFinite(episodes)) values.push("全" + episodes + "集");
    if (score && Number(score.replace(/评分|分|\s/g, "")) > 0)
        values.push("评分 " + score.replace(/评分|分|\s/g, ""));
    const tags = Array.isArray(item.tags) ? item.tags : [];
    for (const value of tags) {
        const tag = clean(value);
        if (tag && !values.includes(tag)) values.push(tag);
        if (values.length >= 3) break;
    }
    return values.join(" · ");
}


// Centre the rail and list as a single composition in the content viewport.
function layout(availableWidth) {
    const narrow = availableWidth < 790;
    const groupWidth = Math.max(0, Math.min(1160, availableWidth - (narrow ? 0 : 64)));
    const categoryWidth = narrow ? 0 : 152;
    const rail = narrow ? 0 : categoryWidth + 32;
    return {narrow, categoryWidth, rail, groupWidth, cardWidth: groupWidth - rail,
            inset: (availableWidth - groupWidth) / 2};
}
