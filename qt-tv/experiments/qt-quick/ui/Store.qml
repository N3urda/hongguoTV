import QtQuick
import "../PlaybackPolicy.js" as PlaybackPolicy

Item {
    id: store
    visible: false
    property string section: "home"
    property bool stageCatalogRoute: true
    property bool tracePerformance: false
    signal loadStage(string stage)
    function markLoad(stage) { if (tracePerformance) loadStage("load-" + stage); }
    readonly property var sidebarItems: [
        {id:"home", label:"推荐", icon:"monitor-play"},
        {id:"browse", label:"找剧", icon:"search"},
        {id:"rank", label:"排行榜", icon:"chart-no-axes-column-increasing"},
        {id:"latest", label:"新剧", icon:"sparkles"},
        {id:"history", label:"历史", icon:"history"},
        {id:"favorites", label:"收藏", icon:"bookmark"},
        {id:"follows", label:"追更", icon:"bell"},
        {id:"downloads", label:"离线下载", icon:"download"},
        {id:"account", label:"我的", icon:"user-round"},
        {id:"settings", label:"设置", icon:"sliders-horizontal"}
    ]
    readonly property var sections: sidebarItems.map(section => section.id)
    property var callbacks: ({})
    property var pageCache: Object.create(null)
    property var catalogIndex: Object.create(null)
    property var catalogOwner: null
    property string currentCacheKey: ""
    property var items: []
    property var schema: ({})
    property var filters: ({})
    property var selections: ({})
    property string channel: "16"
    property string query: ""
    property bool loading: false
    property bool moreLoading: false
    property bool hasMore: false
    property int searchEmptyAdvance: 0
    property string error: ""
    property int generation: 0
    property var cursor: ({})
    property var library: []
    property var libraryRows: []
    readonly property int libraryPageSize: 42
    property var pendingLibrary: ({})
    property int libraryRevision: 0
    property var libraryReaders: []
    property int accountEpoch: 0
    property bool accountPolling: false
    property string owner: ""
    property var account: ({})
    property bool accountBusy: false
    property string accountError: ""
    property var discovery: ({})
    property var suggestions: []
    property string suggestionQuery: ""
    property int suggestionGeneration: 0
    property var playingItem: ({})
    property int episode: 1
    property var playInfo: ({})
    property var mediaOwner: null
    property var nextOwner: null
    property string nextKey: ""
    property var detailCache: ({})
    property bool mediaLoading: false
    property string mediaError: ""
    property int mediaGeneration: 0
    property string mediaUrl: ""
    property string currentVid: ""
    property var seasons: []
    property bool batchBusy: false
    property var recentlySeen: []
    property var preferences: ({})
    property var searchHistory: []
    property var pendingFallback: null
    property var pendingResume: 0
    property string offlineKey: ""
    property var downloadScope: null
    property bool downloading: !!downloadScope || runtime.offline.activeKey !== ""
    function downloaded(item, index) {
        return runtime.offline.episode(String(item.series_id || ""), Number(index));
    }
    function cancelDownload() {
        if (downloadScope) {
            runtime.cancelScope(downloadScope);
            downloadScope = null;
            toast("已取消下载");
        } else runtime.offline.cancel();
    }
    function downloadCurrent() {
        if (downloading) { toast("已有一集在下载，请到离线下载查看"); return; }
        if (offlineKey || mediaLoading || mediaError || !currentVid || episodeLocked(episode)) {
            toast("当前剧集无法下载"); return;
        }
        if (playInfo.drm || playInfo.encrypted || playInfo.downloadable === false) {
            toast("该片源不支持离线下载"); return;
        }
        const item = libraryDrama(playingItem), index = episode;
        if (downloaded(item, index).offline_key) { toast("这一集已下载"); return; }
        const query = sourceQuery(item, currentVid, false, false);
        query.mode = "range";
        query.quality = playInfo.quality || query.quality;
        downloadScope = runtime.requestScope();
        const scope = downloadScope;
        request('/api/v1/play/info', query, null, (d, e) => {
            if (downloadScope !== scope) return;
            downloadScope = null;
            runtime.cancelScope(scope);
            if (e || !d.path) { toast(e || "未取得可下载片源"); return; }
            runtime.offline.download(item, index, d, runtime.resolve(d.path));
        }, "GET", scope);
    }
    Connections {
        target: runtime.offline
        function onFinished(message) { store.toast(message); }
    }
    signal sourceReady(real resume)
    signal pageWillLoad(string target, var nextFilters)
    signal pageCommitted(int appendFrom)
    signal batchChanged
    signal toast(string message)
    signal mediaFailed
    function request(path, params, body, done, method, owner) {
        const id = runtime.request(path, params || {}, body || {}, method || (body ? "POST" : "GET"), owner || store);
        callbacks[id] = done || function () {};
        return id;
    }
    Connections {
        target: runtime
        function onResponse(id, data, error) {
            const cb = store.callbacks[id];
            delete store.callbacks[id];
            if (cb && error !== "__cancelled__")
                cb(data, error);
        }
        function onStartupChanged() {
            if (runtime.ready)
                store.initialize();
        }
    }
    function pref(key, fallback) {
        return preferences[key] !== undefined ? preferences[key] : fallback;
    }
    function setPref(key, value) {
        if (key === "glassMode")
            value = value === 0 ? 0 : 1;
        if (key === "dialogueMix" && [0,20,40,60,80,100].indexOf(value) < 0) value = 0;
        const p = Object.assign({}, preferences);
        p[key] = value;
        if (p.glassMode !== 0)
            p.glassMode = 1;
        preferences = p;
        runtime.setPreference(key, value);
    }
    function initialize() {
        const defaults = {
            sidebarExpanded: !runtime.windowedInput,
            glassMode: 1,
            dialogueMix: 0,
            animations: true,
            startupPage: "home",
            locale: "zh-CN",
            recommendDirection: "all",
            hideSidebar: true,
            portraitBlur: false,
            danmakuRegion: "current",
            prefetchMode: "range",
            decodeMode: "auto",
            autoplay: true,
            autoNext: true,
            seasonAutoplay: true,
            defaultPlaybackSpeed: 1,
            muted: true,
            mediaBackend: "ffmpeg",
            rememberPlaybackRoute: true,
            playbackRouteMemory: {}
        };
        const p = {};
        for (const k in defaults)
            p[k] = runtime.preference(k, defaults[k]);
        preferences = p;
        searchHistory = runtime.preference("searchHistory", []);
        section = sections.indexOf(p.startupPage) >= 0 ? p.startupPage : "home";
        load(section);
        if (section !== "history" && section !== "favorites")
            readLibrary();
        refreshAccount();
        request('/api/v1/search/discovery', {}, null, (d, e) => {
            if (!e)
                discovery = d;
        });
    }
    function params() {
        const p = Object.assign({}, filters);
        delete p.view;
        if (section === "home")
            p.channel = channel;
        if (section === "browse") {
            if (query) {
                p.q = query;
                p.mixed_search = "1";
            } else
                p.selectors = "1";
        }
        if (section === "latest" && filters.view === "calendar")
            p.schema = "1";
        for (const k of ["session_id", "passback", "search_id", "source", "feed_cell", "feed_plan"])
            if (cursor[k])
                p[k] = cursor[k];
        if (cursor.next_offset !== undefined)
            p.offset = cursor.next_offset;
        if (cursor.next_cursor)
            p.cursor = cursor.next_cursor;
        return p;
    }
    function path() {
        if (section === "browse")
            return query ? '/api/v1/lists/search' : '/api/v1/category';
        if (section === "rank")
            return '/api/v1/lists/rank';
        if (section === "latest")
            return filters.view === "calendar" ? '/api/v1/lists/calendar' : '/api/v1/lists/new';
        if (section === "follows")
            return filters.view === "reservations" ? '/api/v1/lists/reservations' : '/api/v1/follow';
        return '/api/v1/lists/recommend';
    }
    function resetCatalogRequest() {
        ++generation;
        const oldOwner = catalogOwner;
        catalogOwner = null;
        if (oldOwner)
            runtime.cancelScope(oldOwner);
    }
    function requestCatalog(path, params, done) {
        if (!catalogOwner)
            catalogOwner = runtime.requestScope();
        return request(path, params, null, done, "GET", catalogOwner);
    }
    function load(target, update, refresh) {
        resetCatalogRequest();
        batchBusy = false;
        const sectionChanged = target !== section;
        pageWillLoad(target, Object.assign({}, sectionChanged ? selections[target] || {} : filters, update || {}));
        markLoad("prepared");
        // Retire the old results before changing their delegate layout. Otherwise
        // rank -> grid builds posters for the old rows, then immediately drops
        // them when the new request clears the model.
        if (sectionChanged && stageCatalogRoute) {
            items = [];
            schema = {};
        }
        markLoad("cleared");
        if (target !== section) {
            selections[section] = filters;
            section = target;
            markLoad("route");
            filters = selections[target] || {};
        }
        if (update)
            filters = Object.assign({}, filters, update);
        markLoad("filters");
        const gen = generation;
        error = "";
        cursor = {};
        hasMore = false;
        searchEmptyAdvance = 0;
        libraryRows = [];
        moreLoading = false;
        if (!sectionChanged || !stageCatalogRoute)
            items = [];
        if (sectionChanged && !stageCatalogRoute)
            schema = {};
        if (["settings", "account", "downloads"].indexOf(section) >= 0) {
            loading = false;
            return;
        }
        currentCacheKey = section + ":" + channel + ":" + query + ":" + JSON.stringify(filters);
        markLoad("reset");
        const cached = pageCache[currentCacheKey];
        if (!refresh && cached && cached.until > Date.now() && section !== "history" && section !== "favorites") {
            restoreCatalog(cached);
            return;
        }
        loading = true;
        if (section === "history" || section === "favorites") {
            readLibrary(e => {
                if (gen !== generation)
                    return;
                loading = false;
                error = e;
                if (e)
                    pageCommitted(-1);
                else
                    applyLibrary();
            });
            return;
        }
        requestCatalog(path(), params(), (d, e) => {
            if (gen !== generation)
                return;
            loading = false;
            error = e;
            if (!e)
                apply(d, false);
            else pageCommitted(-1);
        });
    }
    function catalogCursor(data) {
        const next = {};
        for (const key of ["session_id", "passback", "search_id", "source", "feed_cell", "feed_plan", "next_offset", "next_cursor"])
            if (data[key] !== undefined)
                next[key] = data[key];
        return next;
    }
    function restoreCatalog(snapshot) {
        catalogIndex = snapshot.index;
        cursor = snapshot.cursor;
        schema = snapshot.schema;
        hasMore = snapshot.hasMore;
        items = snapshot.items;
        loading = false;
        pageCommitted(-1);
    }
    function rememberCatalog() {
        const now = Date.now();
        // Refresh recency only when a new result arrives, not on a cache hit.
        delete pageCache[currentCacheKey];
        for (const key of Object.keys(pageCache))
            if (pageCache[key].until <= now)
                delete pageCache[key];
        const keys = Object.keys(pageCache);
        // Keep complete snapshots only: truncating rows would invalidate the cursor.
        let budget = 1200 - items.length;
        if (budget < 0) return;
        for (let i = keys.length - 1; i >= 0; --i) {
            const key = keys[i], size = pageCache[key].items.length;
            if (keys.length - i >= 24 || size > budget) delete pageCache[key];
            else budget -= size;
        }
        pageCache[currentCacheKey] = {
            items: items, index: catalogIndex, schema: schema, cursor: cursor,
            hasMore: hasMore, until: now + 45000
        };
    }
    function apply(d, append) {
        const appendFrom = append ? items.length : -1;
        const index = append ? catalogIndex : Object.create(null);
        const added = [];
        for (const row of (d.items || [])) {
            const key = String(row.series_id || row.actor_id || "");
            if (!key || index[key])
                continue;
            index[key] = true;
            added.push(row.series_id === key ? row : Object.assign({}, row, {series_id: key}));
        }
        catalogIndex = index;
        const advancedSearch = section === "browse" && !!query && d.source === "app"
            && !!d.next_cursor && d.next_cursor !== cursor.next_cursor;
        cursor = catalogCursor(d);
        if (!append)
            // No need to also retain the raw result rows as header state.
            schema = {ranks: d.ranks, filters: d.filters, calendar: d.calendar, dates: d.dates};
        hasMore = d.has_more === true && (!append || added.length > 0 || advancedSearch);
        if (added.length > 0)
            searchEmptyAdvance = 0;
        if (!append && d.search_warning)
            toast(d.search_warning);
        markLoad("apply-items-begin");
        if (!append)
            items = added;
        else if (added.length)
            // Publish one new array to QML while reusing all existing row objects.
            items = items.concat(added);
        markLoad("apply-items-end");
        rememberCatalog();
        markLoad("apply-schema-end");
        pageCommitted(appendFrom);
        // A page can contain only duplicate IDs while one search lane still
        // has a valid new cursor. Bound automatic skips to two per gap.
        if (advancedSearch && hasMore && !added.length && searchEmptyAdvance < 2) {
            searchEmptyAdvance++;
            const gen = generation;
            Qt.callLater(() => { if (gen === generation) more(); });
        }
    }
    function more() {
        if (loading || moreLoading || batchBusy || !hasMore)
            return;
        if (section === "history" || section === "favorites") {
            publishLibrary(items.length);
            return;
        }
        const gen = generation;
        moreLoading = true;
        requestCatalog(path(), params(), (d, e) => {
            if (gen !== generation)
                return;
            moreLoading = false;
            if (e) {
                error = e;
                return;
            }
            apply(d, true);
        });
    }
    function nextBatch() {
        if (batchBusy || loading)
            return;
        batchBusy = true;
        // The explicit batch action supersedes an automatic append. Do not
        // allow both callbacks to commit against the same list/cursor.
        if (moreLoading) {
            resetCatalogRequest();
            moreLoading = false;
        }
        const gen = generation, old = items.map(d => d.series_id);
        const exclude = new Set(recentlySeen.concat(old));
        let attempts = 0;
        function next() {
            store.requestCatalog('/api/v1/lists/recommend', store.params(), (d, e) => {
                if (gen !== store.generation)
                    return;
                if (e) {
                    store.batchBusy = false;
                    store.toast("换一批暂时失败，请再试一次");
                    return;
                }
                const fresh = (d.items || []).filter(x => !exclude.has(x.series_id));
                store.cursor = store.catalogCursor(d);
                if (fresh.length) {
                    store.recentlySeen = Array.from(exclude).slice(-256);
                    store.apply(Object.assign({}, d, {
                        items: fresh
                    }), false);
                    store.batchBusy = false;
                    store.batchChanged();
                    return;
                }
                if (++attempts < 4 && d.has_more) {
                    next();
                    return;
                }
                store.batchBusy = false;
                store.toast("暂时没有新的推荐，请稍后再试");
            });
        }
        next();
    }
    function search(text) {
        text = text.trim();
        if (!text)
            return;
        query = text;
        searchHistory = [text].concat(searchHistory.filter(x => x !== text)).slice(0, 12);
        runtime.setPreference("searchHistory", searchHistory);
        load("browse");
    }
    function suggest(text) {
        suggestionQuery = text;
        const gen = ++suggestionGeneration;
        if (!text.trim()) {
            suggestions = [];
            suggestTimer.stop();
            return;
        }
        suggestTimer.restart();
    }
    Timer {
        id: suggestTimer
        interval: 240
        onTriggered: {
            const gen = store.suggestionGeneration;
            store.request('/api/v1/search/suggestions', {
                q: store.suggestionQuery
            }, null, (d, e) => {
                if (gen === store.suggestionGeneration && !e)
                    store.suggestions = (d.items || []).slice(0, 10);
            });
        }
    }
    function readLibrary(done) {
        if (done)
            libraryReaders.push(done);
        if (writingProgress) { refreshAfterWrite = true; return; }
        const revision = ++libraryRevision, epoch = accountEpoch;
        request('/api/v1/library', {}, null, (d, e) => {
            if (revision !== libraryRevision || epoch !== accountEpoch)
                return;
            if (!e) {
                library = d.entries || [];
                progressOverlay = Object.create(null);
                owner = d.owner_id || "";
            }
            // A later fetch supersedes the data, but all waiting pages must settle.
            const readers = libraryReaders;
            libraryReaders = [];
            for (const reader of readers)
                reader(e);
        });
    }
    function cover(item) {
        if (!item)
            return "";
        const primary = item.cover || "";
        // Current Qt image plugins cannot decode HEIC; use the API's signed
        // compatible fallback rather than downloading a known unsupported file.
        return /\.hei[cf](?:\?|$)/i.test(primary) && item.cover_fallback ? item.cover_fallback : primary;
    }
    function libraryEntry(item) {
        return progressOverlay[item.series_id] || library.find(x => x && x.drama && String(x.drama.series_id) === String(item.series_id)) || {};
    }
    function isFavorite(item) {
        return Number(libraryEntry(item).favorite_at || 0) > 0;
    }
    function isLiked(item) {
        return (libraryEntry(item).liked_videos || []).some(x => String(x.video_id) === currentVid);
    }
    function applyLibrary() {
        const field = section === "history" ? "last_played_at" : filters.view === "likes" ? "liked_at" : "favorite_at";
        // Keep only references in sort order; materialize card data on demand.
        libraryRows = library.filter(x => x && x.drama && x.drama.series_id && Number(x[field]) > 0)
            .sort((a, b) => Number(b[field]) - Number(a[field]));
        publishLibrary(-1);
    }
    function publishLibrary(appendFrom) {
        const start = Math.max(0, appendFrom);
        const end = Math.min(libraryRows.length, start + libraryPageSize);
        const rows = libraryRows.slice(start, end).map(x => Object.assign({}, x.drama, {
            resume_episode: x.episode, resume_video_id: x.video_id,
            resume_position: x.position, resume_duration: x.duration, resume_completed: x.completed
        }));
        hasMore = end < libraryRows.length;
        items = start ? items.concat(rows) : rows;
        pageCommitted(appendFrom);
    }
    function libraryDrama(item) {
        // Match the core's bounded library schema and the web client's basicDrama.
        const drama = {};
        for (const key of ["series_id", "title", "cover", "cover_fallback", "intro", "score",
                           "episode_count", "tags", "season_index", "is_multi_season",
                           "content_type", "video_category_type", "following_update", "followed",
                           "follow_count", "show_update_frequency", "latest_watched_episode",
                           "has_watched_latest_episode", "series_status"]) {
            if (item[key] !== undefined && item[key] !== null)
                drama[key] = item[key];
        }
        if (typeof drama.intro === "string")
            drama.intro = Array.from(drama.intro).slice(0, 1000).join("");
        if (Array.isArray(drama.tags))
            drama.tags = drama.tags.slice(0, 8);
        if (typeof drama.score === "number" && Number.isFinite(drama.score))
            drama.score = String(drama.score);
        else if (typeof drama.score !== "string")
            delete drama.score;
        return drama;
    }
    function toggleLibrary(kind, item) {
        pageCache = {};
        const key = kind + ":" + item.series_id + ":" + (kind === "like" ? currentVid : "");
        if (pendingLibrary[key])
            return;
        pendingLibrary[key] = true;
        const epoch = accountEpoch;
        const selected = kind === "favorite" ? isFavorite(item) : isLiked(item);
        request('/api/v1/library', {}, {
            owner_id: owner,
            action: kind,
            drama: libraryDrama(item),
            value: !selected,
            video_id: kind === "like" ? currentVid : "",
            episode: episode
        }, (d, e) => {
            delete pendingLibrary[key];
            if (epoch !== accountEpoch)
                return;
            if (e) {
                toast(e);
                return;
            }
            readLibrary(e => {
                if (!e && (section === "history" || section === "favorites"))
                    applyLibrary();
            });
        });
    }
    function follow(item) {
        request('/api/v1/follow', {}, {
            series_id: item.series_id,
            enabled: !item.following_update
        }, (d, e) => {
            if (e) {
                toast(e);
                return;
            }
            playingItem = Object.assign({}, playingItem, {
                following_update: !item.following_update
            });
            if (section === "follows")
                load(section);
        });
    }
    function removeLibrary(id, all, done) {
        pageCache = {};
        const kind = section === "history" ? "history" : filters.view === "likes" ? "likes" : "favorites";
        request('/api/v1/library', {}, {
            owner_id: owner,
            action: all ? "clear" : "remove",
            kind: kind,
            series_id: id || ""
        }, (d, e) => {
            if (e)
                toast(e);
            else {
                if (kind === "history") lastProgressKey = "";
                load(section, null, true);
            }
            if (done)
                done(e);
        });
    }
    function routeKey(item) { return PlaybackPolicy.memoryKey(item,pref("quality",""),runtime.mediaBackend,pref("decodeMode","auto")); }
    property int decoderRetries: 0
    property bool fullRouteAttempted: false
    function retryCompatible(position, decoderFailure) {
        const previous = playInfo, item = playingItem, vid = currentVid;
        if (previous.mode !== "range" || mediaLoading || offlineKey || fullRouteAttempted) return false;
        const label = parseInt(previous.quality, 10);
        const coded = Math.min(Number(previous.video_width), Number(previous.video_height));
        const failed = Math.min(label > 0 ? label : Infinity, coded > 0 ? coded : Infinity);
        if (decoderFailure && previous.decoder_recovery && vid && failed > 360 && failed <= 1080 && decoderRetries < 3) {
            // Keep the directory, current episode and preference intact. The existing
            // media scope and generation retire this request on a swipe or episode change.
            const gen = mediaGeneration, epoch = accountEpoch;
            const query = sourceQuery(item, vid, false, false);
            query.mode = "range";
            query.decoder_limit = String(failed - 1);
            ++decoderRetries;
            pendingResume = position;
            mediaLoading = true;
            request('/api/v1/play/info', query, null, (d,e) => {
                if (gen !== mediaGeneration || vid !== currentVid || epoch !== accountEpoch) return;
                const size = !e && d && Math.min(Number(d.video_width),Number(d.video_height));
                if (!d || !d.path || !d.decoder_recovery || !(size > 0 && size < failed)) {
                    mediaLoading = false;
                    retryCompatible(position, false);
                    return;
                }
                // A temporary limit must not remove manual choices from the menu.
                const tiers = (previous.qualities || []).slice();
                for (const tier of (d.qualities || []))
                    if (tiers.indexOf(tier) < 0) tiers.push(tier);
                playInfo = Object.assign({}, d, {qualities:tiers});
                mediaUrl = runtime.resolve(d.path);
                mediaLoading = false;
                sourceReady(position);
            }, "GET", mediaOwner);
            return true;
        }
        // Last resort: retain the original full-download route, once only.
        const remember = !decoderRetries && !decoderFailure;
        play(item, episode, position, true);
        if (remember) pendingFallback = {generation:mediaGeneration,key:routeKey(item),codec:String(previous.video_codec||"")};
        return true;
    }
    function confirmCompatibleRoute(position,frames) {
        const p=pendingFallback;
        if (!p || p.generation!==mediaGeneration || frames<5 || position<1500 || playInfo.mode!=="full") return;
        pendingFallback=null;
        if (pref("rememberPlaybackRoute",true) && /^(bytevc1|hevc|h265)$/i.test(String(playInfo.video_codec||"")) && (!p.codec || p.codec===playInfo.video_codec))
            setPref("playbackRouteMemory",PlaybackPolicy.remember(pref("playbackRouteMemory",{}),p.key,playInfo,Date.now()));
    }
    function detailQuery(item, playbackDirectory) {
        const query = {series_id: String(item.series_id || "")};
        if (item.content_type) query.content_type = String(item.content_type);
        if (playbackDirectory) query.playback_directory = "1";
        return query;
    }
    function sourceQuery(item, vid, force, speculative) {
        const q = {series_id: item.series_id, vid: vid,
            mode: force || pref("rememberPlaybackRoute",true) && PlaybackPolicy.remembered(pref("playbackRouteMemory",{}),routeKey(item),Date.now()) ? "full" : pref("prefetchMode", "range"),
            quality: pref("quality", ""), codec_mode: pref("decodeMode", "auto")};
        if (force) q.fallback = "1";
        if (speculative) q.prefetch = "1";
        if (item.content_type) q.content_type = String(item.content_type);
        return q;
    }
    property var previewWarm: null
    property int previewWarmHits: 0
    function cancelPreviewWarm() {
        const pending = previewWarm;
        previewWarm = null;
        if (pending) runtime.cancelScope(pending.owner);
    }
    function warmPreview(item) {
        if (!item || !item.series_id || !item.vid || item.series_id === playingItem.series_id) return;
        const q = sourceQuery(item, String(item.vid), false, false), key = JSON.stringify(q);
        if (q.mode !== "range" || previewWarm && previewWarm.key === key && previewWarm.until > Date.now()) return;
        cancelPreviewWarm();
        const pending = {key:key, owner:runtime.requestScope(), until:Date.now()+20000, data:null};
        previewWarm = pending;
        q.prefetch = "1";
        q.preview_warm = "1";
        request('/api/v1/play/info', q, null, (d, e) => {
            if (previewWarm !== pending) return;
            if (!e && d.path && d.mode === "range") previewWarm = Object.assign({}, pending, {data:d});
        }, "GET", pending.owner);
    }
    function readyWarmPreview(q) {
        const pending = previewWarm;
        return pending && pending.key === JSON.stringify(q) && pending.until > Date.now() ? pending.data : null;
    }
    function hasWarmPreview(item) {
        return !!(item && item.vid && readyWarmPreview(sourceQuery(item, String(item.vid), false, false)));
    }
    function takeWarmPreview(q) {
        const data = readyWarmPreview(q);
        if (!data) return null;
        // The background lookup has a smaller budget and may only have seen
        // the base ladder. Do not promote that partial list to foreground.
        if (data.quality_provisional === true) {
            cancelPreviewWarm();
            return null;
        }
        previewWarmHits++;
        cancelPreviewWarm();
        return data;
    }
    function cancelPrefetch() {
        if (nextOwner) runtime.cancelScope(nextOwner);
        nextOwner = null;
        nextKey = "";
    }
    function prepareNext(remaining) {
        const episodes = playingItem.episodes || [];
        if (remaining <= 0 || remaining > 25000 || mediaLoading || mediaError || episode >= episodes.length)
            return;
        if (offlineKey || !pref("autoNext",true) || episodeLocked(episode+1)) return;
        const vid = String(episodeRow(playingItem, episode+1).video_id || "");
        const q = sourceQuery(playingItem, vid, false, true), key = JSON.stringify(q);
        if (!vid || key === nextKey) return;
        cancelPrefetch();
        nextKey = key;
        nextOwner = runtime.requestScope();
        request('/api/v1/play/info', q, null, function () {}, "GET", nextOwner);
    }
    property var previewPromotion: null
    property bool abandonedPreview: false
    function retargetPreview(item) {
        if (!item || !item.series_id || item.series_id === playingItem.series_id
            || !previewPromotion || !mediaLoading || abandonedPreview)
            return;
        // An in-flight preview has no decoder frame to preserve. Retire it
        // now rather than letting a stale directory or source win the debounce.
        ++mediaGeneration;
        abandonedPreview = true;
        previewPromotion = null;
        const stale = mediaOwner;
        mediaOwner = null;
        if (stale) runtime.cancelScope(stale);
    }
    function promotePreview() {
        if (previewPromotion)
            previewPromotion();
    }
    function play(item, ep, resume, force, previewOnly, localOnly) {
        const gen = ++mediaGeneration;
        decoderRetries = 0;
        fullRouteAttempted = !!force;
        pendingResume = resume || 0;
        previewPromotion = null;
        abandonedPreview = false;
        pendingFallback = null;
        if (mediaOwner) runtime.cancelScope(mediaOwner);
        mediaOwner = runtime.requestScope();
        const scope = mediaOwner, retiredNext = nextOwner;
        if (retiredNext) runtime.adoptScope(retiredNext, scope);
        nextOwner = null;
        nextKey = "";
        // Keep the speculative reader until the foreground request has joined
        // the Go cache. Cancelling it before that can retire the shared source.
        function retireNext() { if (retiredNext) runtime.cancelScope(retiredNext); }
        mediaLoading = true;
        mediaError = "";
        playingItem = item;
        episode = ep || 1;
        playInfo = {};
        seasons = [];
        currentVid = "";
        offlineKey = "";
        if (!previewOnly && (localOnly || section === "downloads")) {
            const local = downloaded(item, episode);
            retireNext();
            if (!local.offline_key) {
                failMedia("这一集未下载");
                return;
            }
            offlineKey = local.offline_key;
            playInfo = local;
            mediaUrl = local.offline_url;
            mediaLoading = false;
            pendingResume = resume || local.offline_position || 0;
            sourceReady(pendingResume);
            return;
        }
        const record = libraryEntry(item);
        const recordedEpisode = Number(record.episode || item.resume_episode || 0);
        const recordedId = String(record.episode ? record.video_id || "" : item.resume_video_id || "");
        const hint = recordedEpisode === Number(episode) && recordedId ? recordedId
            : episode === 1 ? String(item.vid || "") : "";
        let directory = null, directoryDone = false, attempted = "", sourceError = "", resolved = false;
        let directoryRequested = false;
        const cached = detailCache[item.series_id];
        const embeddedDirectory = !force && episodeRow(item, episode).video_id;
        const cachedDirectory = !force && cached && cached.until > Date.now() && episodeRow(cached.value, episode).video_id;
        function alive() { return gen === store.mediaGeneration && !resolved; }
        function fail(message) { retireNext(); resolved = true; store.failMedia(message); }
        function directoryVid() {
            if (!directory) return "";
            const wanted = Number(store.episode), match = episodeRow(directory, wanted);
            return String(match && match.video_id || (wanted === 1 ? directory.vid : "") || "");
        }
        function resolve(detail, vid) {
            if (!alive() || !vid || attempted === vid) return;
            attempted = vid;
            store.currentVid = vid;
            const query = store.sourceQuery(detail, vid, force, false);
            function received(d, e) {
                retireNext();
                if (!alive()) return;
                if (e || !d.path) {
                    sourceError = e || "未取得播放地址";
                    const alternative = directoryVid();
                    if (alternative && alternative !== attempted) resolve(directory || item, alternative);
                    else if (directoryDone) fail(sourceError);
                    else ensureDirectory();
                    return;
                }
                resolved = true;
                store.playInfo = d;
                store.mediaUrl = runtime.resolve(d.path);
                store.mediaLoading = false;
                store.pendingResume = resume || 0;
                store.sourceReady(resume || 0);
            }
            const warm = !force && store.section === "home" && store.episode === 1 ? store.takeWarmPreview(query) : null;
            if (warm) received(warm, "");
            else store.request('/api/v1/play/info', query, null, received, "GET", scope);
        }
        function detailReady(detail, error) {
            if (gen !== store.mediaGeneration) return;
            directoryDone = true;
            if (!error && detail) {
                directory = Object.assign({}, item, detail);
                store.playingItem = directory;
            }
            if (!alive()) return;
            const vid = directoryVid() || hint;
            if (!attempted && vid || sourceError && vid && vid !== attempted) resolve(directory || item, vid);
            else if (!attempted || sourceError) fail(sourceError || error || "没有可播放的剧集");
        }
        function ensureDirectory() {
            if (gen !== store.mediaGeneration || directoryRequested) return;
            directoryRequested = true;
            if (embeddedDirectory) {
                detailReady(item, "");
            } else if (cachedDirectory) {
                detailReady(cached.value, "");
            } else {
                request('/api/v1/series/detail', detailQuery(item, true), null, (d, e) => {
                    if (gen !== store.mediaGeneration) return;
                    if (!e) {
                        detailCache[item.series_id] = {value:d, until:Date.now()+600000};
                        const keys = Object.keys(detailCache);
                        if (keys.length > 24) delete detailCache[keys[0]];
                    }
                    detailReady(d, e);
                }, "GET", scope);
            }
        }
        function requestSeasons() {
            request('/api/v1/series/seasons', {series_id: item.series_id}, null, (d, e) => {
                if (gen === mediaGeneration && !e) seasons = d.items || [];
            }, "GET", scope);
        }
        if (previewOnly) {
            // Full playback can adopt the current preview without restarting
            // the decoder. Do not compete with preview source resolution.
            previewPromotion = function () {
                if (gen !== store.mediaGeneration) return;
                store.previewPromotion = null;
                ensureDirectory();
                requestSeasons();
            };
            if (hint) resolve(item, hint);
            else ensureDirectory();
        } else {
            // A recorded episode takes precedence over a stale directory.
            if (hint && ((recordedEpisode === Number(episode) && recordedId)
                         || !embeddedDirectory && !cachedDirectory))
                resolve(item, hint);
            ensureDirectory();
            requestSeasons();
        }
    }
    function episodeCount(item) {
        if (item.episode_count > 0) return Number(item.episode_count);
        const rows = item.episodes || [];
        return rows.reduce((last, row) => Math.max(last, Number(row && row.index) || 0), rows.length);
    }
    readonly property int totalEpisodes: episodeCount(playingItem)
    function episodeRow(item, index) {
        const rows = item.episodes || [], row = rows[index - 1];
        return row && (!row.index || Number(row.index) === index) ? row :
            rows.find(x => x && Number(x.index) === index) || {};
    }
    function episodeLocked(index, item) {
        if (!item && offlineKey) return !downloaded(playingItem, index).offline_key;
        const ep = episodeRow(item || playingItem, index);
        return ep.locked === true && ep.locked_inferred !== true;
    }
    function score(item) {
        return String(item.score || "").trim().replace(/^评分\s*/, "").replace(/\s*分$/, "");
    }
    function failMedia(message) {
        mediaError = message;
        mediaLoading = false;
        mediaFailed();
    }
    property var progressOverlay: Object.create(null)
    property var queuedProgress: Object.create(null)
    property bool writingProgress: false
    property bool refreshAfterWrite: false
    property string lastProgressKey: ""
    function flushProgress() {
        if (writingProgress) return;
        const id = Object.keys(queuedProgress)[0];
        if (!id) {
            if (refreshAfterWrite) { refreshAfterWrite = false; readLibrary(); }
            return;
        }
        const write = queuedProgress[id], epoch = accountEpoch;
        delete queuedProgress[id];
        writingProgress = true;
        request('/api/v1/library', {ack:"1"}, write.body, (d,e) => {
            if (epoch !== accountEpoch) return;
            writingProgress = false;
            if (e && !queuedProgress[id]) {
                lastProgressKey = "";
                toast("进度保存失败：" + e);
            }
            flushProgress();
        });
    }
    function saveProgress(position, duration) {
        if (offlineKey) { runtime.offline.savePosition(offlineKey, position, duration); return; }
        if (!playingItem.series_id || position < 1000 || duration < 1000)
            return;
        if (!currentVid) return;
        const id = String(playingItem.series_id);
        const key = JSON.stringify([id, currentVid, episode, Math.round(position), duration]);
        if (lastProgressKey === key) return;
        lastProgressKey = key;
        // Do not let an older GET replace a newer local playhead.
        ++libraryRevision;
        if (libraryReaders.length) refreshAfterWrite = true;
        const body = {
            owner_id: owner,
            action: "progress",
            drama: libraryDrama(playingItem),
            episode: episode,
            video_id: currentVid,
            position: position / 1000,
            duration: duration / 1000,
            completed: duration - position < 5000
        };
        const next = Object.assign({}, libraryEntry(playingItem), body, {last_played_at:Date.now()});
        const overlay = Object.assign(Object.create(null), progressOverlay);
        overlay[id] = next;
        progressOverlay = overlay;
        queuedProgress[id] = {body:body};
        flushProgress();
    }
    function refreshVisibleProgress() {
        if (section !== "history" && section !== "favorites") return;
        const row = progressOverlay[playingItem.series_id];
        if (!row) return;
        const i = items.findIndex(x => String(x.series_id) === String(playingItem.series_id));
        if (i < 0) return;
        const copy = items.slice();
        copy[i] = Object.assign({}, copy[i], {resume_episode:row.episode, resume_position:row.position,
            resume_duration:row.duration, resume_completed:row.completed, resume_video_id:row.video_id});
        items = copy;
    }
    function refreshAccount() {
        if (accountPolling || accountBusy)
            return;
        accountPolling = true;
        const epoch = accountEpoch;
        request('/api/v1/account', {}, null, (d, e) => {
            accountPolling = false;
            if (epoch !== accountEpoch)
                return;
            accountError = e;
            if (!e) {
                const changed = !!account.logged_in !== !!d.logged_in ||
                    (account.profile || {}).uid !== (d.profile || {}).uid;
                account = d;
                if (changed && d.logged_in) {
                    resetAccountState();
                    readLibrary();
                }
            }
        });
    }
    function resetAccountState() {
        accountEpoch++;
        progressOverlay = Object.create(null);
        queuedProgress = Object.create(null);
        lastProgressKey = "";
        writingProgress = false;
        refreshAfterWrite = false;
        pageCache = {};
        library = [];
        owner = "";
    }
    function accountAction(action, body) {
        if (accountBusy)
            return;
        accountBusy = true;
        accountError = "";
        if (action === "login" || action === "logout")
            resetAccountState();
        request('/api/v1/account/' + action, {}, body || {}, (d, e) => {
            accountBusy = false;
            accountError = e;
            if (!e) {
                account = d;
            }
            if (!e || libraryReaders.length || action === "login" || action === "logout")
                readLibrary();
            refreshAccount();
        });
    }
    Timer {
        interval: 2500
        repeat: true
        running: store.section === "account" && runtime.ready
        onTriggered: store.refreshAccount()
    }
}
