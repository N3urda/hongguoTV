import QtQuick
import QtQuick.Window
import QtQuick.Controls
import QtQuick.Effects
import QtMultimedia
import "ui"
import "PlaybackPolicy.js" as PlaybackPolicy
import "CoverHandoff.js" as CoverHandoff
import "HidSpring.js" as HidSpring

Window {
    id: window
    width: 1280
    height: 720
    visible: true
    color: "black"
    title: Qt.application.displayName
    readonly property bool compact: width < 650 || runtime.windowedInput && width / Math.max(1, height) < 1.22
    minimumWidth: runtime.desktop ? 480 : 0
    minimumHeight: runtime.desktop ? 320 : 0
    readonly property real designWidth: compact ? 720 : 1920
    readonly property real designHeight: compact ? 720 * height / width : 1080
    readonly property real contentLeft: compact ? 144 : 256
    // Keep raster size independent from update cadence. Linear reconstruction
    // belongs on each intermediate layer, not only the final surface.
    property bool retainChromeButtons: true
    property int chromeButtonsCreated: 0
    property int chromeButtonsRemoved: 0
    // Low-resolution Dual Kawase applies a separate filter on the way back up.
    property real backdropBlurSpread: .3
    property bool prewarmPanels: true
    property int panelPoolRevision: 0
    property int panelPrewarmed: 0
    property bool warmingMenu: false
    property var warmIncubators: ({})
    property var coldIncubators: ({})
    property int coldPanelSerial: 0
    property var warmFailures: ({})
    readonly property bool menuWarmComplete: {
        const revision = panelPoolRevision;
        return ["player-speed", "player-quality", "player-dialogueMix", "player-interactions", "player-episodes"].every(key => !!panelPool[key] || !!warmFailures[key]);
    }
    function warmNextMenu() {
        if (warmingMenu || !prewarmPanels || !reusePanels) return;
        const kind = ["speed", "quality", "dialogueMix", "interactions", "episodes"].find(kind => !panelPool["player-" + kind] && !warmFailures["player-" + kind]);
        if (!kind) return;
        const key = "player-" + kind, started = Date.now();
        warmingMenu = true;
        const incubation = panelComponent.incubateObject(canvas, {
            shell:window, app:app, nav:nav, spec:menuDefinition(kind,null),
            layerName:"warm-"+kind, visible:false, enabled:false, z:0
        }, Qt.Asynchronous);
        if (!incubation) { warmingMenu=false; return; }
        warmIncubators[key] = incubation;
        function completed(status) {
            if (status !== Component.Ready && status !== Component.Error) return;
            delete warmIncubators[key];
            warmingMenu = false;
            if (status === Component.Ready) {
                const panel = incubation.object;
                if (reusePanels && !panelPool[key]) {
                    panelPool[key] = panel;
                    panelPoolRevision++;
                    panelPrewarmed++;
                    notePanel("prewarm-wall", key, started);
                } else panel.destroy();
            } else {
                warmFailures[key] = true;
                panelPoolRevision++;
                console.warn("Menu prewarm failed", kind);
            }
        }
        incubation.onStatusChanged = completed;
        completed(incubation.status);
    }
    Timer {
        interval: 120
        repeat: true
        running: window.prewarmPanels && window.reusePanels && !window.warmingMenu && !window.menuWarmComplete && runtime.ready && window.active && window.decodedFrames>0 && !window.modals.length
        onTriggered: window.warmNextMenu()
    }
    property bool reusePanels: true
    property int panelCreates: 0
    property int panelReuses: 0
    property var panelTimings: []
    property var panelPool: ({})
    function notePanel(phase, key, started) {
        panelTimings = panelTimings.concat([{phase:phase, key:key, at:Date.now(), elapsed:Date.now()-started}]).slice(-32);
    }
    property bool linearBlurSampling: true
    property int lastBackdropFrame: -1
    property int lastBackdropGeneration: -1
    property int videoBackdropCaptures: 0
    property int backdropBlendInterruptions: 0
    property int backdropShortFades: 0
    property double lastBackdropCaptureAt: 0
    property int materialCaptures: 0
    property int materialCompleted: 0
    property int videoBackdropCompleted: 0
    component CaptureTrace: Connections {
        required property var captured
        property bool isVideo: false
        target: runtime.probeEnabled && window.tracePerformance ? captured : null
        function onScheduledUpdateCompleted() {
            if (isVideo) window.videoBackdropCompleted++;
            else window.materialCompleted++;
        }
    }
    readonly property bool dynamicBackdropActive: dynamicBackground.visible
    property bool safeBackdropFade: true
    property bool refreshPausedBackdrop: true
    property bool phaseAlignedBackdrop: true
    property double nextBackdropDue: 0
    property int backdropMinGap: 20
    property double lastBackdropScheduledAt: 0
    property int videoBackdropInterval: 33
    property int materialInterval: 33
    property bool asynchronousPages: false
    // Catalog incubation reduced stalls but delayed first usable content on TCL.
    // Full incubation still delays complete-screen readiness on TCL.
    property bool asynchronousCatalog: false
    property bool incubateOverscan: true
    property bool compactRankOverscan: true
    property bool virtualCatalog: true
    property bool virtualCatalogGrid: true
    property bool lazyCatalogHeaders: true
    property bool resetCatalogScroll: true
    readonly property real catalogRenderedOffset: pageLoader.item ? pageLoader.item.renderedOffset || 0 : 0
    property bool reuseGridSlots: true
    property bool pinGridLayers: true
    property int catalogLayerPins: 0
    function heldLayerCount() { return pageLoader.item && pageLoader.item.heldLayerCount ? pageLoader.item.heldLayerCount() : 0; }
    property bool retainHeaderSchemas: true
    property bool retainCatalogHeaders: true
    property int catalogHeaderCreates: 0
    property alias stageCatalogRoute: app.stageCatalogRoute
    property int catalogCreates: 0
    property int catalogRemoves: 0
    property bool retainCatalogItems: true
    property bool directPoster: true
    property bool lazyChoices: true
    property bool compactNavigationRegistry: true
    readonly property int registeredNavigationNodes: nav.nodeCount
    readonly property int catalogResidents: pageLoader.item && pageLoader.item.residentCount !== undefined ? pageLoader.item.residentCount : 0
    readonly property int catalogColumns: pageLoader.item && pageLoader.item.columns !== undefined ? pageLoader.item.columns : 0
    function materializeNavigationTarget(key) {
        if (pageLoader.item && pageLoader.item.materializeTarget) pageLoader.item.materializeTarget(key);
    }
    function isCatalogPage(view) { return pageLoader.active && pageLoader.item === view; }
    property bool retainCorePages: true
    property bool optimizeHiddenMaterials: true
    // Only suspend captures after every material consumer is fully invisible.
    // The video backdrop has its own independent, unchanged frame budget.
    readonly property bool materialCaptureNeeded: !optimizeHiddenMaterials || !(opened && progress === 1
        && playerChrome.shown === 0 && app.pref("hideSidebar", true) && !details && modals.length === 0)
    readonly property bool backgroundCaptureActive: materialCapture.running
    readonly property int videoBackdropFade: safeBackdropFade && videoBackdropInterval <= 50
        ? Math.min(Math.round(videoBackdropInterval * .8), Math.max(1, backdropMinGap))
        : Math.round(videoBackdropInterval * .8)
    readonly property var homeBackdropItem: homeLoader.item && homeLoader.item.selected.series_id ? homeLoader.item.selected : app.playingItem
    readonly property bool homePreviewScene: app.section === "home" && !opened && progress <= .001
    readonly property string selectedPreviewId: String(homeBackdropItem.series_id || "")
    property string decodedPreviewId: ""
    readonly property real homePictureOpacity: decodedPreviewId !== "" && decodedPreviewId === homeBackdropBlend.committedId ? 1 : 0
    // A fallback entry returns to the cover first. Fade the live preview
    // back into its home viewport once the cover has landed.
    property real homePreviewReveal: homePreviewScene ? 1 : 0
    Behavior on homePreviewReveal {
        enabled: window.animations && !window.fromHome && window.homePreviewScene
        NumberAnimation { duration: 180; easing.type: Easing.OutQuad }
    }
    readonly property real homePreviewVideoOpacity: homePictureOpacity * (fromHome ? 1 : homePreviewReveal)
    readonly property real foregroundPreviewOpacity: homePreviewVideoOpacity * (1 - homeBackdropBlend.holdOpacity)
    readonly property bool previewHandoffBusy: homeBackdropBlend.capturing || coverFade.running
    readonly property bool previewHandoffWaiting: homePreviewScene && homeBackdropBlend.showWaiting
    readonly property int materialHeight: Math.ceil(192 * designHeight / designWidth)
    property alias canvas: canvas
    property alias app: app
    property alias navigation: nav
    property alias videoOutput: video
    property alias materialA: controlA
    property alias materialB: controlB
    property alias panelMaterialA: panelA
    property alias panelMaterialB: panelB
    readonly property bool materialReady: sampleA.captured && sampleB.captured
    readonly property real materialWeight: canvas.captureA ? canvas.blend : 1 - canvas.blend
    readonly property bool frosted: app.pref("glassMode", 1) === 1
    readonly property bool animations: app.pref("animations", true)
    property bool opened: false
    property bool details: false
    property var detailItem: null
    property bool detailPlaybackOrigin: false
    property string detailReturnFocus: ""
    property int endRemaining: -1
    property bool controlsVisible: true
    readonly property string section: app.section
    property string lastPlayerControl: "player-episodes"
    property real progress: presentationMotion.value
    function smooth(value) {
        const t = Math.max(0, Math.min(1, value));
        return t * t * (3 - 2 * t);
    }
    // The list must already be visible when the shrinking cover reaches it.
    readonly property real navigationProgress: smooth(progress / .72)
    readonly property bool coverMorphActive: !fromHome && sourceFace !== null
        && (opened || displayProgress > 0)
    // This remains the natural, live card. Reveal it behind the docked
    // cover before fading the overlay, so the background cannot leak through.
    function sourceCoverOpacity(face) {
        return coverMorphActive && sourceFace === face ? CoverHandoff.sourceOpacity(displayProgress) : 1;
    }
    readonly property real controlsProgress: smooth((progress - .55) / .45)
    property real sidebarProgress: sidebarMotion.value
    readonly property real sidebarDiameter: 102
    readonly property real playbackBackDiameter: 83
    readonly property real sidebarLeft: compact ? 16 : 48
    readonly property real sidebarRestWidth: sidebarDiameter + 210 * sidebarProgress
    readonly property bool hideSidebarInPlayback: app.pref("hideSidebar", true)
    // Details can launch playback without a visible rail. Do not introduce
    // a fake rail there, or steal it when "keep sidebar" is enabled.
    readonly property bool sharedPlaybackBack: hideSidebarInPlayback && !detailPlaybackOrigin
    readonly property real sidebarShape: sharedPlaybackBack
        ? Math.max(0, Math.min(1, visualProgress >= 0 ? visualProgress : sidebarPresentationMotion.value)) : 0
    property real backVisibilityAtExit: 1
    readonly property real playbackBackX: !hideSidebarInPlayback && !detailPlaybackOrigin
        ? sidebarLeft + sidebarRestWidth + 24 : sidebarLeft
    readonly property real playbackBackY: 36

    property bool fromHome: true
    property var morphCard: null
    property var sourceFace: null
    property string morphCover: ""
    property string morphSeries: ""
    property rect savedRect: Qt.rect(0, 0, 1920, 1080)
    // Near the handoff both directions track the real card's scroll and
    // focus scale. Release that tracking after entering the moving phase so
    // distant list changes cannot pull an already expanding player around.
    readonly property rect trackedReturnRect: {
        const coords = morphTracker.item && morphTracker.item.coordinates;
        const live = opened ? 1 - smooth((displayProgress - CoverHandoff.docked) / .09) : 1;
        if (!coords || !coords.valid || live <= 0) return savedRect;
        return Qt.rect(
            savedRect.x + (coords.origin.x - savedRect.x) * live,
            savedRect.y + (coords.origin.y - savedRect.y) * live,
            savedRect.width + (coords.xAxis.x - savedRect.width) * live,
            savedRect.height + (coords.yAxis.y - savedRect.height) * live);
    }
    property int previousCardIndex: 0
    property int homeTabIndex: 3
    property real focusDirection: 0
    property string returnFocus: "home-card-0"
    property var modals: []
    property var modalItems: []
    property var modalSpec: modals.length ? modals[modals.length - 1] : null
    property string toastMessage: ""
    property alias phoneInput: phoneSearch
    property bool userPaused: false
    property bool picoCinemaActive: false
    property int picoCinemaGeneration: -1
    readonly property bool canOpenPicoCinema: runtime.picoCinema && opened && !picoCinemaActive
        && !app.offlineKey && !app.mediaLoading && !app.mediaError
        && /^http:\/\/127\.0\.0\.1:\d+\//.test(app.mediaUrl) && player.duration > 0
    function openPicoCinema() {
        if (!canOpenPicoCinema) return;
        const data = JSON.stringify({source: app.mediaUrl, title: app.playingItem.title || "",
            episode: app.episode, position: player.position, playing: !userPaused, speed: player.playbackRate,
            width: sourceVideoWidth, height: sourceVideoHeight});
        picoCinemaGeneration = app.mediaGeneration;
        picoCinemaActive = true; // Pause the Qt decoder before starting the spatial one.
        runtime.launchPicoCinema(data);
    }
    Timer {
        interval: 200
        repeat: true
        running: window.picoCinemaActive
        onTriggered: {
            const reply = runtime.takePicoCinemaResult();
            if (!reply) return;
            const r = JSON.parse(reply);
            if (window.picoCinemaGeneration === app.mediaGeneration) {
                if (!r.error) {
                    if (r.position >= 0) {
                        const at = Math.min(r.position, Math.max(0, player.duration - 1));
                        if (player.seekable) player.position = at;
                        window.pendingSeek = at;
                        if (window.pausedAt) window.pausedPosition = at;
                    }
                    window.userPaused = !r.playing;
                }
                if (r.error) app.toast("空间影院暂不可用，已返回原播放器");
            }
            window.picoCinemaActive = false;
            if (r.completed && window.picoCinemaGeneration === app.mediaGeneration) window.ended();
        }
    }
    readonly property bool previewAllowed: app.pref("recommendDirection", "all") === "all" || (app.pref("recommendDirection", "all") === "portrait" ? portrait : !portrait)
    readonly property bool playbackRequested: !picoCinemaActive && !userPaused && !freezeVideo && (opened || app.section === "home" && app.pref("autoplay", true) && previewAllowed)
    onPlaybackRequestedChanged: syncPlaying()
    property bool pendingEnd: false
    property int endingGeneration: -1
    readonly property bool keepAwake: active && (playbackRequested && (app.mediaLoading || app.mediaError === "")
        || runtime.probeEnabled && tracePerformance)
    onKeepAwakeChanged: runtime.setKeepAwake(keepAwake)
    property real videoAlpha: 0
    property real pendingSeek: -1
    readonly property var player: mediaController
    property bool sharedSprings: true
    readonly property int sharedSpringCount: springClock.activeCount
    readonly property bool sharedSpringTicking: springClock.ticking
    readonly property bool sharedSpringScope: springClock.shared
    // Keep catalog route scheduling unchanged. Share the clock where startup
    // latency was measured: home focus, playback and their live transitions.
    SpringClock {
        id: springClock
        shared: window.sharedSprings && (app.section === "home" || window.opened || window.progress > .001)
    }
    property bool tracePerformance: false
    property var performanceEvents: []
    function performanceMark(stage) {
        if (tracePerformance)
            performanceEvents = performanceEvents.concat([{stage:stage, at:Date.now(), generation:app.mediaGeneration, frames:decodedFrames}]).slice(-128);
    }
    property int decodedFrames: 0
    property bool danmaku: false
    readonly property int dialogueMix: supportsDialogueMix ? app.pref("dialogueMix", 0) : 0
    readonly property bool supportsDialogueMix: runtime.mediaBackend === "ffmpeg"
    readonly property bool dialogueActive: dialogueAudio.active
    readonly property string dialogueError: dialogueAudio.error
    readonly property var audioStatistics: dialogueAudio.statistics
    readonly property bool loadingPicture: app.mediaError === "" && (app.mediaLoading || videoAlpha < .99)
    property bool libraryBusy: false
    readonly property bool buffering: player.mediaStatus === MediaPlayer.BufferingMedia || player.mediaStatus === MediaPlayer.StalledMedia
    property size decodedSize: Qt.size(0, 0)
    readonly property bool tlsAvailable: runtime.tlsAvailable
    readonly property int sourceVideoWidth: decodedSize.width > 0 ? decodedSize.width : (app.playInfo.video_width || video.videoSink.videoSize.width)
    readonly property int sourceVideoHeight: decodedSize.height > 0 ? decodedSize.height : (app.playInfo.video_height || video.videoSink.videoSize.height)
    readonly property bool portrait: sourceVideoHeight > sourceVideoWidth
    readonly property int videoStatus: player.mediaStatus
    readonly property bool videoSeekable: player.seekable
    readonly property string videoError: player.errorString
    readonly property int videoDuration: player.duration
    readonly property int playbackState: player.playbackState
    readonly property int videoPosition: player.position
    readonly property string focusedId: nav.current
    readonly property string focusedLayer: nav.layer
    readonly property int modalDepth: modals.length
    readonly property string modalTitle: modalSpec ? modalSpec.title || "" : ""
    readonly property bool filtersExpanded: pageLoader.item ? pageLoader.item.filtersOpen || false : false
    readonly property int itemCount: app.items.length
    readonly property bool loading: app.loading
    readonly property string catalogError: app.error
    readonly property string mediaError: app.mediaError
    readonly property real playbackRate: player.playbackRate
    readonly property int episode: app.episode
    readonly property bool mediaLoading: app.mediaLoading
    readonly property string searchQuery: app.query
    readonly property string playingId: app.playingItem.series_id || ""
    readonly property real pageOffset: app.section === "settings" && settingsLoader.item ? settingsLoader.item.offset : pageLoader.item ? pageLoader.item.offset || 0 : 0
    readonly property bool ready: runtime.ready
    // Test snapshots must not subscribe every node geometry to a live binding.
    function snapshotPlayerControls() { return {content:playerChrome.content, settings:playerChrome.settings}; }
    function snapshotFocusTargets() { return nav.nodes.filter(n => nav.usable(n)).map(n => ({
                id: n.navId,
                layer: n.navLayer,
                x: nav.rect(n).x,
                y: nav.rect(n).y,
                material: n.materialCoordinates ? {
                    valid:n.materialCoordinates.valid,
                    origin:{x:n.materialCoordinates.origin.x,y:n.materialCoordinates.origin.y},
                    xAxis:{x:n.materialCoordinates.xAxis.x,y:n.materialCoordinates.xAxis.y},
                    yAxis:{x:n.materialCoordinates.yAxis.x,y:n.materialCoordinates.yAxis.y},
                    revision:n.materialCoordinates.revision
                } : null
            })); }
    function ended() {
        if (!active) { pendingEnd = true; return; }
        if (!opened) {
            if (app.section === "home" && playbackRequested) {
                player.position = 0;
                syncPlaying();
            }
            return;
        }
        // Completion must survive a disabled auto-next, a locked episode or a slow season lookup.
        save();
        if (app.offlineKey) {
            if (app.pref("autoNext", true) && !app.episodeLocked(app.episode + 1))
                playEpisode(app.episode + 1, true);
            else { userPaused = true; wakeControls(); }
            return;
        }
        if (!app.pref("autoNext", true)) {
            wakeControls();
            return;
        }
        if (app.episode < app.totalEpisodes) {
            if (app.episodeLocked(app.episode + 1)) {
                wakeControls();
                app.toast("下一集暂不可播放");
            } else playEpisode(app.episode + 1, true);
            return;
        }
        if (endingGeneration === app.mediaGeneration) return;
        endingGeneration = app.mediaGeneration;
        if (!app.pref("seasonAutoplay", true)) {
            finishSeason(null);
            return;
        }
        const gen = app.mediaGeneration, owner = app.accountEpoch, item = app.playingItem;
        function current() { return window.active && window.opened && gen === app.mediaGeneration && owner === app.accountEpoch; }
        if (app.episode < (item.episode_count || 0) || !(item.episodes || []).length) {
            app.toast("本季集列表不完整，连续播放已暂停"); return;
        }
        app.request('/api/v1/series/seasons', {series_id:item.series_id}, null, (d,e) => {
            if (!current()) return;
            if (e) { app.toast("连续播放已暂停：" + e); return; }
            const rows = d.items || [], matches = rows.filter(x => String(x.series_id) === String(item.series_id));
            if (matches.length > 1) { app.toast("系列季号不一致，连续播放已暂停"); return; }
            function continueFrom(season) {
                if (!current()) return;
                if (!(season > 0)) { app.toast("下一季数据无效，连续播放已暂停"); return; }
                const next = rows.filter(x => Number(x.season_index) === season + 1);
                if (next.length > 1 || (!next.length && rows.some(x => Number(x.season_index) > season + 1))) {
                    app.toast("系列剧季列表不完整，连续播放已暂停"); return;
                }
                const successor = next[0];
                if (successor && successor.upcoming !== true && successor.playable === true) {
                    if (!successor.series_id || String(successor.series_id) === String(item.series_id) || !successor.vid || !(successor.episode_count > 0)) {
                        app.toast("下一季数据无效，连续播放已暂停"); return;
                    }
                    app.toast("继续播放第" + (season + 1) + "季");
                    window.save();
                    window.userPaused = false;
                    window.videoAlpha = 0;
                    app.play(successor, 1, 0, false);
                } else window.finishSeason(successor);
            }
            if (!rows.length) { window.finishSeason(null); return; }
            const season = matches.length ? Number(matches[0].season_index) : 0;
            if (season > 0) continueFrom(season);
            else app.request('/api/v1/series/next-season', {series_id:item.series_id}, null, (relation,error) => {
                if (current()) { if (error) app.toast("连续播放已暂停："+error); else continueFrom(Number(relation.current_season)); }
            });
        });
    }
    function finishSeason(upcoming) {
        wakeControls();
        if (upcoming && upcoming.upcoming === true) {
            if (app.account.logged_in === true && upcoming.reservation_id && upcoming.reserved !== true) {
                confirm("预约下一季？", (upcoming.title || "下一季") + "待上线，预约后会在上线时提醒。", () => reserve(upcoming), "预约");
                return;
            }
            app.toast("本季已播放完，下一季待上线");
        }
        if (app.account.logged_in === true && String(app.playingItem.series_status) === "0" && app.playingItem.following_update !== true && app.playingItem.followed !== true) {
            confirm("追更这部短剧？", "追更后可在追更页查看更新。", () => app.follow(app.playingItem), "追更");
            return;
        }
        showEndRecommendations();
    }
    function showEndRecommendations() {
        app.request('/api/v1/lists/recommend', {
            channel: app.channel
        }, null, (d, e) => {
            if (!opened || e)
                return;
            showPanel({
                title: "接着看点什么",
                subtitle: "本剧相关推荐",
                width: 1200,
                height: 520,
                countdown: true,
                cardsHorizontal: true,
                cards: (d.items || []).filter(x => x.series_id !== app.playingItem.series_id).slice(0, 8),
                options: [],
                onSelect: item => enterPlayback(item, null, false),
                onClose: () => {
                    endTimer.stop();
                    endRemaining = -1;
                }
            });
            endRemaining = 30;
            endTimer.start();
        });
    }
    Timer {
        id: endTimer
        interval: 1000
        repeat: true
        onTriggered: {
            if (!window.modals.length || !window.modalSpec.countdown || nav.current !== "modal-" + window.modals.length + "-card-0") {
                stop();
                window.endRemaining = -1;
                return;
            }
            if (--window.endRemaining <= 0) {
                const item = window.modalSpec.cards[0];
                window.closePanel(() => window.enterPlayback(item, null, false));
                stop();
            }
        }
    }
    property real visualProgress: -1
    property bool freezeVideo: false
    property bool expanded: false
    property bool fromCard: !fromHome
    readonly property int homeDelegatesCreated: homeLoader.item ? homeLoader.item.delegatesCreated : 0
    readonly property int homeDelegatesRemoved: homeLoader.item ? homeLoader.item.delegatesRemoved : 0
    readonly property int mediaGeneration: app.mediaGeneration
    property int currentCard: homeLoader.item ? homeLoader.item.selectedIndex : 0
    property int focusRow: nav.layer === "sidebar" ? 0 : nav.layer === "player" ? 4 : 3
    property int focusIndex: 0
    property int testSeek: 0
    property int firstFrameTimeout: 35000
    property bool optimizeVideo: true
    property bool optimizeCards: true
    property bool cullCards: true
    property bool nativeCardVideo: false
    property int videoGeometryChanges: 0
    property real displayProgress: visualProgress >= 0 ? visualProgress : progress
    onVisualProgressChanged: if (visualProgress <= 0) clearSettledMorph()
    onTestSeekChanged: player.position = testSeek
    onFreezeVideoChanged: syncPlaying()
    SpringValue {
        id: presentationMotion
        target: window.opened ? 1 : 0
        response: .6
        damping: 1
        exactProfile: HidSpring.profile(response, damping)
        animations: window.animations
        onRunningChanged: if (!running && !window.opened) Qt.callLater(window.clearSettledMorph)
    }
    SpringValue {
        id: sidebarPresentationMotion
        target: window.opened && window.sharedPlaybackBack ? 1 : 0
        response: .4
        damping: presentationMotion.damping
        exactProfile: HidSpring.profile(response, damping)
        animations: window.animations
    }
    SpringValue {
        id: sidebarMotion
        target: nav.layer === "sidebar" && app.pref("sidebarExpanded", true) ? 1 : 0
        response: .48
        damping: 1
        animations: window.animations
    }
    Behavior on videoAlpha {
        enabled: window.animations
        NumberAnimation {
            duration: 250
            easing.type: Easing.InOutSine
        }
    }
    function time(ms) {
        const s = Math.floor(Math.max(0, ms) / 1000);
        return Math.floor(s / 60) + ":" + ("0" + s % 60).slice(-2);
    }
    function preview(item) {
        if (window.opened || window.progress > .001 || window.previewHandoffBusy)
            return;
        window.fromHome = true;
        window.clearMorph();
        if (opened || app.section !== "home" || !item.series_id)
            return;
        if (app.playingItem.series_id !== item.series_id || app.abandonedPreview) {
            userPaused = false;
            save();
            videoAlpha = 0;
            app.play(item, 1, 0, false, true);
        } else
            syncPlaying();
    }
    property double pausedAt: 0
    property int pausedGeneration: -1
    property real pausedPosition: 0
    property bool pausedMediaError: false
    function rememberPause() {
        if (!pausedAt && !app.mediaLoading && app.mediaUrl && player.playbackState === MediaPlayer.PlayingState) {
            pausedAt=Date.now();pausedGeneration=app.mediaGeneration;pausedPosition=player.position;
        }
    }
    function syncPlaying() {
        if (!player) return;
        if (active && playbackRequested && !app.mediaLoading && !app.mediaError) {
            const refresh=!app.offlineKey && (pausedMediaError || PlaybackPolicy.stalePause(pausedAt,Date.now(),app.mediaUrl,pausedGeneration,app.mediaGeneration));
            if (refresh && app.playingItem.series_id) {
                const at=pendingSeek>=0?pendingSeek:Math.max(player.position,pausedPosition);
                pausedAt=0;pausedMediaError=false;
                app.play(app.playingItem,app.episode,at,true);
            } else {pausedAt=0;player.play();}
        } else {
            rememberPause();player.pause();
        }
    }
    function recoverPlayback(message, decoderFailure) {
        if (app.mediaLoading || app.mediaError || String(player.source) !== app.mediaUrl)
            return;
        if (!active || !playbackRequested) {
            pausedMediaError = true;
            return;
        }
        const position = pendingSeek >= 0 ? pendingSeek : player.position;
        player.pause();
        if (app.mediaUrl.indexOf("/minireel-proxy/media/") < 0 || !app.retryCompatible(position, decoderFailure))
            app.failMedia(message);
    }
    function togglePlayback() {
        userPaused = player.mediaStatus===MediaPlayer.EndOfMedia && !app.mediaLoading ? false : !userPaused;
        syncPlaying();
    }
    function save() {
        if (opened && !app.mediaLoading && !app.mediaError && pendingSeek < 0 && window.videoAlpha > .99)
            app.saveProgress(player.position, player.duration);
    }
    function clearSettledMorph() {
        if (!opened && progress === 0 && visualProgress <= 0) clearMorph();
    }
    function clearMorph() {
        sourceFace = null;
        morphCard = null;
        morphCover = "";
        morphSeries = "";
    }
    function faceRect(face) {
        const a = face.mapToItem(canvas, 0, 0), b = face.mapToItem(canvas, face.width, face.height);
        return Qt.rect(a.x, a.y, b.x - a.x, b.y - a.y);
    }
    function enterPlayback(item, card, home, forcedEpisode) {
        if (!item.series_id)
            return;
        userPaused = false;
        if (!opened) {
            returnFocus = nav.current;
            // Only a live preview of this exact item can turn into playback
            // without a poster handoff.
            fromHome = home && decodedPreviewId === String(item.series_id) && homePreviewVideoOpacity > .99 && !previewHandoffBusy;
            const face = card ? (card.face || card) : null, bounds = face ? faceRect(face) : null;
            const onScreen = bounds && bounds.width > 0 && bounds.height > 0 && bounds.y < designHeight
                && bounds.y + bounds.height > 0 && bounds.x < designWidth && bounds.x + bounds.width > 0;
            sourceFace = onScreen ? face : null;
            morphCard = onScreen ? card : null;
            morphCover = sourceFace && sourceFace.source ? String(sourceFace.source) : app.cover(item);
            morphSeries = String(item.series_id);
            savedRect = onScreen ? bounds : Qt.rect(0, 0, designWidth, designHeight);
        }
        const progressEntry = app.libraryEntry(item);
        const resumeFromPreview = home && !opened && progressEntry.episode
            && (progressEntry.completed || Number(progressEntry.episode) !== app.episode || Number(progressEntry.position) * 1000 > player.position + 1200);
        if (resumeFromPreview || app.playingItem.series_id !== item.series_id || (!home && !opened) || forcedEpisode > 0 || home && (!!app.mediaError || app.abandonedPreview)) {
            save();
            videoAlpha = 0;
            const entry = progressEntry;
            const downloaded = app.section === "downloads";
            let ep = Number(entry.episode) || 1, pos = (Number(entry.position) || 0) * 1000;
            if (entry.completed) {
                const count = app.episodeCount(item);
                ep = count > 0 && ep >= count ? 1 : ep + 1;
                pos = 0;
            }
            app.play(item, downloaded ? item.offline_episode : forcedEpisode > 0 ? forcedEpisode : ep,
                downloaded || forcedEpisode > 0 ? 0 : pos, false, false, downloaded);
        } else if (home)
            app.promotePreview();
        if (!opened) player.playbackRate = app.pref("defaultPlaybackSpeed", 1);
        opened = true;
        controlsVisible = true;
        Qt.callLater(() => nav.set("player-center"));
        syncPlaying();
        hideTimer.restart();
    }
    function leavePlayback() {
        app.cancelPrefetch();
        if (!opened)
            return;
        save();
        if (app.offlineKey) runtime.offline.refreshPositions();
        else app.refreshVisibleProgress();
        backVisibilityAtExit = playerChrome.shown;
        details = detailPlaybackOrigin;
        if (sourceFace)
            savedRect = faceRect(sourceFace);
        opened = false;
        if (!animations) Qt.callLater(clearSettledMorph);
        player.playbackRate = 1;
        userPaused = false;
        controlsVisible = false;
        Qt.callLater(() => {
            if (!nav.set(returnFocus)) {
                if (details) nav.set("detail-back");
                else enterPage(false);
            }
        });
        syncPlaying();
    }
    function focusSidebar() {
        if (opened)
            return;
        Qt.inputMethod.hide();
        nav.set("side-" + app.section);
    }
    function activateSection(target, enter) {
        if (app.sections.indexOf(target) < 0)
            return;
        const requestedInput = nav.inputRevision;
        if (opened)
            leavePlayback();
        if (target !== app.section) {
            if (target !== "home") app.cancelPreviewWarm();
            performanceMark("section-begin-" + target);
            save();
            performanceMark("section-load-" + target);
            app.load(target);
            performanceMark("section-store-return-" + target);
            syncPlaying();
            performanceMark("section-end-" + target);
        }
        if (enter)
            Qt.callLater(() => {
                if (app.section === target && nav.inputRevision === requestedInput && !opened && !details && !modals.length)
                    enterPage(target === "browse");
            });
    }
    function pageLoaded() {
        performanceMark("page-ready-" + app.section);
        if (entryRetry.running) entryRetry.tryEntry();
    }
    function pageEntryId() {
        if (app.section === "home")
            return app.loading ? "" : app.error ? "home-retry" : app.items.length
                ? homeLoader.item ? homeLoader.item.entry() : "home-card-0" : "home-top-3";
        if (app.section === "browse") return "search-input";
        if (app.section === "downloads") return runtime.offline.entries.length ? "download-play-0" : app.downloading ? "download-cancel" : "download-empty";
        if (app.section === "settings") return "settings-quality-0";
        if (app.section === "account")
            return app.account.logged_in ? "account-logout" : app.account.phase === "mfa" ? "mfa-verify"
                : app.account.qr_login_available ? "account-qr" : "account-country";
        return app.loading ? "catalog-loading" : app.items.length ? "catalog-card-0" : "catalog-retry";
    }
    function enterPage(keyboard) {
        entryRetry.stop();
        if (opened || details || modals.length) return;
        nav.layer = "page";
        entryRetry.requestedSection = app.section;
        entryRetry.requestedInput = nav.inputRevision;
        entryRetry.keyboard = keyboard;
        entryRetry.attempts = 0;
        entryRetry.start();
        entryRetry.tryEntry();
    }
    Timer {
        id: entryRetry
        property string requestedSection: ""
        property int requestedInput: 0
        property bool keyboard: false
        property int attempts: 0
        interval: 35
        repeat: true
        function tryEntry() {
            // Automatic focus repair is not a new user request. Keep waiting for
            // the intended cell, but cancel on any later key/tap/scope change.
            if (window.opened || window.details || window.modals.length || nav.layer !== "page"
                    || app.section !== requestedSection || nav.inputRevision !== requestedInput) {
                stop();
                return true;
            }
            const id = window.pageEntryId();
            if (id && nav.set(id)) {
                if (app.loading && id === "catalog-loading") return false;
                stop();
                if (keyboard && app.section === "browse") nav.find(id).activate();
                return true;
            }
            return false;
        }
        onTriggered: {
            if (tryEntry()) return;
            const building = app.section === "home" ? homeLoader.status === Loader.Loading
                : app.section === "settings" ? settingsLoader.status === Loader.Loading : pageLoader.status === Loader.Loading;
            if (++attempts >= 90 && !app.loading && !building) {
                stop();
                nav.first("page");
            }
        }
    }
    function back() {
        if (modals.length) {
            closePanel();
            return;
        }
        if (details) {
            closeDetails();
            return;
        }
        if (opened) {
            if (controlsVisible) {
                controlsVisible = false;
                return;
            }
            leavePlayback();
            return;
        }
        if (nav.layer !== "sidebar") {
            focusSidebar();
            return;
        }
        confirm("退出红果 TV？", "下次打开可以继续观看。", () => Qt.quit(), "退出");
    }
    function openOfflineLibrary() {
        if (opened) leavePlayback();
        activateSection("downloads", true);
    }
    Shortcut {
        sequences: [StandardKey.Find]
        enabled: runtime.desktop && runtime.ready && !window.opened && !window.details && !window.modals.length
        onActivated: window.activateSection("browse", true)
    }
    Shortcut {
        sequence: "Ctrl+D"
        enabled: runtime.desktop && runtime.ready && !window.details && !window.modals.length
        onActivated: window.openOfflineLibrary()
    }
    function wakeControls() {
        if (opened) {
            const was = controlsVisible;
            controlsVisible = true;
            if (!was)
                nav.set("player-center");
            hideTimer.restart();
        }
    }
    function seek(seconds) {
        if (player.duration > 0)
            player.position = Math.max(0, Math.min(player.duration, player.position + seconds * 1000));
        wakeControls();
    }
    function playEpisode(index, automatic) {
        if (index < 1 || index > app.totalEpisodes || app.episodeLocked(index))
            return;
        userPaused = false;
        save();
        videoAlpha = 0;
        app.play(app.playingItem, index, 0, false, false, !!app.offlineKey);
        if (!automatic) wakeControls();
    }
    function anchor(node) {
        if (!node)
            return null;
        const r = faceRect(node);
        return {
            x: r.x,
            y: r.y,
            width: r.width,
            height: r.height
        };
    }
    function showPanel(spec) {
        spec = Object.assign({
            returnFocus: nav.current,
            returnLayer: nav.layer
        }, spec);
        const previous = modalItems[modalItems.length - 1];
        if (previous)
            previous.enabled = false;
        modals = modals.concat([spec]);
        nav.layer = "modal-" + modals.length;
        nav.current = "";
        const started = Date.now(), cacheKey = reusePanels ? spec.cacheKey || "" : "";
        let panel = cacheKey ? panelPool[cacheKey] : null;
        if (panel && !panel.visible) {
            panelReuses++;
            panel.prepare(spec, "modal-" + modals.length, 30 + modals.length);
            notePanel("reuse", cacheKey, started);
        } else if (reusePanels) {
            // Keep ownership of the modal scope while Qt incubates the cold menu.
            // Back can cancel it before a single visual delegate has completed.
            const pending = {pending:true, token:++coldPanelSerial, layerName:"modal-"+modals.length, enabled:true,
                close:function(done) {
                    window.finishClosePanel(pending);
                    if (done) Qt.callLater(done);
                }};
            modalItems = modalItems.concat([pending]);
            const incubation = panelComponent.incubateObject(canvas, {
                shell:window, app:app, nav:nav, spec:spec,
                layerName:pending.layerName, visible:false, enabled:false, z:30+modals.length
            }, Qt.Asynchronous);
            coldIncubators[pending.token] = incubation;
            function ready(status) {
                if (pending.completed || status!==Component.Ready && status!==Component.Error) return;
                pending.completed = true;
                delete coldIncubators[pending.token];
                const index = modalItems.indexOf(pending);
                if (status===Component.Error) {
                    if (index>=0) {
                        finishClosePanel(pending);
                        app.toast("暂时无法打开菜单，请重试");
                    }
                    return;
                }
                const item = incubation.object;
                if (index<0) { item.destroy(); return; }
                const items=modalItems.slice();
                items[index]=item;
                modalItems=items;
                panelCreates++;
                item.prepare(spec,pending.layerName,30+index+1);
                notePanel("cold-async-wall",cacheKey || spec.title || "",started);
            }
            if (incubation) { incubation.onStatusChanged=ready; ready(incubation.status); }
            else ready(Component.Error);
            Qt.inputMethod.hide();
            return;
        } else {
            panel = panelComponent.createObject(canvas, {
                shell: window, app: app, nav: nav, spec: spec,
                layerName: "modal-" + modals.length, z: 30 + modals.length
            });
            if (panel) panelCreates++;
            notePanel("create", cacheKey || spec.title || "", started);
        }
        if (!panel) {
            modals = modals.slice(0, -1);
            if (previous)
                previous.enabled = true;
            Qt.callLater(() => {
                if (!nav.set(spec.returnFocus)) { nav.layer = spec.returnLayer; nav.first(nav.layer); }
            });
            app.toast("暂时无法打开菜单，请重试");
            return;
        }
        modalItems = modalItems.concat([panel]);
        Qt.inputMethod.hide();
    }
    function closePanel(done) {
        const panel = modalItems[modalItems.length - 1];
        if (panel)
            panel.close(done);
    }
    function finishClosePanel(panel) {
        const index = modalItems.indexOf(panel);
        if (index < 0)
            return;
        const wasTop = index === modalItems.length - 1, removed = modals[index];
        const specs = modals.slice(), items = modalItems.slice();
        specs.splice(index, 1);
        items.splice(index, 1);
        if (!wasTop && specs[index] && specs[index].returnLayer === panel.layerName) {
            specs[index].returnFocus = removed.returnFocus;
            specs[index].returnLayer = removed.returnLayer;
        }
        modals = specs;
        modalItems = items;
        if (removed.onClose)
            removed.onClose();
        const cacheKey = reusePanels ? removed.cacheKey || "" : "";
        if (!panel.pending && cacheKey && (!panelPool[cacheKey] || panelPool[cacheKey] === panel)) {
            panel.visible = false;
            panel.enabled = false;
            panel.afterClose = null;
            panelPool[cacheKey] = panel;
            panelPoolRevision++;
        } else if (!panel.pending) panel.destroy();
        if (!wasTop)
            return;
        const previous = items[items.length - 1];
        if (previous)
            previous.enabled = true;
        Qt.callLater(() => {
            if (!nav.set(removed.returnFocus)) {
                nav.layer = removed.returnLayer;
                if (!nav.first(nav.layer))
                    enterPage(false);
            }
            if (opened)
                hideTimer.restart();
        });
    }
    function replacePanel(spec) {
        if (!modalSpec)
            return;
        const next = Object.assign({}, spec, {
            returnFocus: modalSpec.returnFocus,
            returnLayer: modalSpec.returnLayer
        });
        modals = modals.slice(0, -1).concat([next]);
        const panel = modalItems[modalItems.length - 1];
        if (panel)
            panel.spec = next;
    }
    function confirm(title, message, yes, label, destructive) {
        showPanel({
            title: title,
            message: message,
            width: 620,
            height: 330,
            options: [
                {
                    label: "取消"
                },
                {
                    label: label || "确认",
                    destructive: destructive !== false,
                    action: yes
                }
            ]
        });
    }
    function input(title, initial, done, digits) {
        showPanel({
            title: title,
            width: 700,
            height: digits ? 660 : 400,
            input: true,
            digits: digits,
            initial: initial,
            options: [
                {
                    label: "取消"
                },
                {
                    label: "完成",
                    primary: true,
                    action: done
                }
            ]
        });
    }
    function chooseCountry(done) {
        showPanel({
            title: "选择国家或地区",
            width: 620,
            height: 560,
            columns: 2,
            options: [["+86", "中国大陆"], ["+852", "中国香港"], ["+853", "中国澳门"], ["+886", "中国台湾"], ["+62", "印度尼西亚"], ["+95", "缅甸"], ["+63", "菲律宾"], ["+84", "越南"], ["+855", "柬埔寨"], ["+81", "日本"], ["+82", "韩国"], ["+65", "新加坡"], ["+60", "马来西亚"], ["+971", "阿联酋"]].map(x => ({
                        label: x[1] + " " + x[0],
                        action: () => done(x[0])
                    }))
        });
    }
    function menuDefinition(kind, node) {
        const common = {cacheKey:"player-"+kind, anchor:anchor(node), width:480, height:372};
        if (kind === "dialogueMix") {
            return Object.assign({}, common, {
                title: "人声提取 · GTCRN",
                width: 480,
                height: 420,
                subtitle: supportsDialogueMix ? "0% 使用原声 · 100% 使用提取人声" : "系统播放器暂不支持人声增强，请切回默认播放器。",
                message: dialogueError,
                options: [0, 20, 40, 60, 80, 100].map(v => ({
                            label: v === 0 ? "0% · 关闭" : v + "%",
                            selected: dialogueMix === v,
                            enabled: v === 0 || supportsDialogueMix,
                            action: () => { app.setPref("dialogueMix", v); if (dialogueError) dialogueAudio.retry(); }
                        }))
            });
        }
        if (kind === "speed") {
            return Object.assign({}, common, {
                title: "播放倍速",
                options: [.5, .75, 1, 1.25, 1.5, 2].map(v => ({
                            label: v + "x",
                            selected: player.playbackRate === v,
                            action: () => player.playbackRate = v
                        }))
            });
        }
        if (kind === "quality") {
            return Object.assign({}, common, {
                title: "清晰度",
                height: 156 + Math.ceil(((app.playInfo.qualities || []).length + 1) / 2) * 72,
                options: [""].concat(app.playInfo.qualities || []).map(v => ({
                            label: v || "自动",
                            selected: app.pref("quality", "") === v,
                            action: () => {
                                app.setPref("quality", v);
                                const pos = player.position;
                                videoAlpha = 0;
                                app.play(app.playingItem, app.episode, pos, false);
                            }
                        }))
            });
        }
        if (kind === "episodes") {
            const total = app.totalEpisodes;
            return Object.assign({}, common, {
                title: "选集",
                subtitle: "第" + app.episode + "集 · 全" + total + "集",
                width: 620,
                height: 620,
                columns: 4,
                virtualOptions: true,
                focusIndex: app.episode - 1,
                options: Array.from({
                    length: total
                }, (_, i) => ({
                            label: String(i + 1),
                            selected: i + 1 === app.episode,
                            enabled: !app.episodeLocked(i + 1),
                            action: () => playEpisode(i + 1)
                        }))
            });
        }
        if (kind === "interactions") return Object.assign({}, common, {
            title: "互动",
            anchor: anchor(node),
            width: 420,
            height: 590,
            columns: 1,
            options: [
                {
                    label: app.downloaded(app.playingItem, app.episode).offline_key ? "本集已下载" : "下载本集",
                    enabled: !app.downloading && !app.mediaLoading && !app.mediaError
                        && !app.downloaded(app.playingItem, app.episode).offline_key,
                    action: () => app.downloadCurrent()
                },
                {
                    label: danmaku ? "弹幕：开启" : "弹幕：关闭",
                    action: () => danmaku = !danmaku
                },
                {
                    label: "发弹幕",
                    action: () => input("发弹幕", "", text => playerAction("danmaku", {
                                text: text,
                                offset_ms: player.position
                            }), false)
                },
                {
                    label: app.isLiked(app.playingItem) ? "已点赞" : "点赞",
                    action: () => app.toggleLibrary("like", app.playingItem)
                },
                {
                    label: app.playingItem.following_update ? "取消追更" : "追更",
                    action: () => app.follow(app.playingItem)
                },
                {
                    label: "评论",
                    action: () => openComments(null)
                }
            ]
        });
        return null;
    }
    function playerMenu(kind, node) {
        const cached = menuDefinition(kind,node);
        if (cached) { showPanel(cached); return; }
        const a = anchor(node), common = {
            anchor: a,
            width: 480,
            height: 372
        };
        if (kind === "seasons") {
            showPanel(Object.assign({}, common, {
                title: "系列剧",
                width: 760,
                height: 650,
                columns: 1,
                options: app.seasons.map(d => ({
                            label: d.title || "系列剧",
                            action: () => d.playable === false ? reserve(d) : enterPlayback(d, null, false)
                        }))
            }));
        }
    }
    function openInteractions(node) {
        showPanel(menuDefinition("interactions",node || nav.find("player-interactions")));
    }

    function playerAction(action, extra, done) {
        app.request('/api/v1/player/action', {}, Object.assign({
            series_id: app.playingItem.series_id,
            vid: app.currentVid,
            action: action
        }, extra || {}), (d, e) => {
            if (e)
                app.toast(e);
            else if (done)
                done(d);
        });
    }
    function openComments(comment) {
        showPanel({
            title: comment ? "回复" : "评论",
            width: 760,
            height: comment ? 820 : 840,
            discussion: true,
            parentComment: comment || null,
            options: []
        });
    }
    function openDetails(item) {
        detailReturnFocus = nav.current;
        detailItem = item || app.playingItem;
        details = true;
        Qt.callLater(() => nav.set("detail-back"));
        hideTimer.stop();
    }
    function playFromDetails(item, card, episode) {
        if (!opened) {
            detailPlaybackOrigin = true;
            enterPlayback(item, card, false, episode);
            details = false;
        } else {
            closeDetails();
            enterPlayback(item, null, false, episode);
        }
    }
    function closeDetails() {
        detailPlaybackOrigin = false;
        details = false;
        Qt.callLater(() => nav.set(detailReturnFocus || "player-details"));
        if (opened)
            wakeControls();
    }
    function showPlaybackError() {
        if (modalSpec && modalSpec.title === "暂时无法播放")
            return;
        showPanel({
            title: "暂时无法播放",
            focusIndex: 1,
            message: app.mediaError || player.errorString,
            width: 700,
            height: 360,
            error: true,
            options: [
                {
                    label: "播放诊断",
                    action: () => diagnostics()
                },
                {
                    label: "重试播放",
                    primary: true,
                    action: () => app.play(app.playingItem, app.episode, decodedFrames && videoAlpha > 0 ? player.position : app.pendingResume, true)
                }
            ]
        });
    }
    function diagnostics() {
        app.request('/api/v1/player/diagnostics', {
            series_id: app.playingItem.series_id,
            vid: app.currentVid
        }, null, (d, e) => showPanel({
                title: "播放诊断",
                width: 1000,
                height: 700,
                message: e || JSON.stringify(d, null, 2),
                options: []
            }));
    }
    function manageLibrary() {
        const subject = app.section === "history" ? "观看记录" : app.filters.view === "likes" ? "点赞" : "收藏";
        function remove(id, all) {
            if (libraryBusy)
                return;
            libraryBusy = true;
            app.removeLibrary(id, all, e => {
                libraryBusy = false;
                if (!e)
                    closePanel();
            });
        }
        showPanel({
            title: "管理" + subject,
            focusIndex: app.libraryRows.length ? 1 : 0,
            virtualOptions: true,
            width: 740,
            height: 620,
            columns: 1,
            options: [
                {
                    label: "清空全部",
                    close: false,
                    destructive: true,
                    action: () => confirm("清空全部" + subject + "？", "清空后无法恢复。", () => remove("", true), "清空")
                }
            ].concat(app.libraryRows.map(({drama: d}) => ({
                        label: d.title,
                        close: false,
                        action: () => remove(d.series_id, false)
                    })))
        });
    }
    function reserve(item) {
        app.request('/api/v1/reservation', {}, {
            item_id: item.reservation_id || item.series_id,
            reserved: !item.reserved
        }, (d, e) => {
            app.toast(e || "预约状态已更新");
            if (!e)
                app.load(app.section, {}, true);
        });
    }
    function openNotifications() {
        app.request('/api/v1/notifications', {}, null, (d, e) => showPanel({
                title: "通知",
                width: 720,
                height: 680,
                message: e || ((d.items || []).length === 0 ? "暂无通知\n追更和预约更新后会在这里显示。" : ""),
                columns: 1,
                options: e || !(d.items || []).length ? [] : [
                    {
                        label: "全部标为已读",
                        action: () => app.request('/api/v1/notifications', {}, {
                                all: true
                            }, (r, error) => {
                                if (error)
                                    app.toast(error);
                            })
                    }
                ].concat(d.items.map(x => ({
                            label: (x.title || "更新通知") + (x.message || x.text ? "\n" + (x.message || x.text) : ""),
                            action: () => app.request('/api/v1/notifications', {}, {
                                    id: x.id
                                }, (r, error) => {
                                    if (error)
                                        app.toast(error);
                                })
                        })))
            }));
    }
    function showActor(actor, selected, owner) {
        app.request('/api/v1/actors/works', {
            actor_id: actor.id
        }, null, (d, e) => showPanel({
                title: actor.name || "演员作品",
                width: 1100,
                height: 780,
                message: e,
                cardColumns: 4,
                cards: d.items || [],
                options: [],
                onSelect: selected || function (item) {
                    enterPlayback(item, null, false);
                }
            }), "GET", owner || window);
    }
    function showLicenses() {
        showPanel({
            title: "第三方许可",
            width: 900,
            height: 770,
            columns: 1,
            options: runtime.thirdPartyLicenses().map(entry => ({
                label: entry.name + "  ·  " + entry.terms,
                close: false,
                action: () => showLicenseDocument(entry)
            }))
        });
    }
    function showLicenseDocument(entry) {
        const document = runtime.licenseDocument(entry.id);
        showPanel({
            title: entry.name,
            subtitle: entry.terms,
            width: 1040,
            height: 830,
            licenseDocument: document,
            message: document ? "" : "无法读取许可正文。"
        });
    }
    property var scanSession: null
    function scanInput(kind, done, country) {
        app.request('/api/v1/number-input', {}, {
            kind: kind,
            country_code: country || "+86"
        }, (d, e) => {
            if (e) {
                app.toast(e);
                return;
            }
            scanSession = {
                id: d.session || d.id,
                done: done
            };
            showPanel({
                title: "手机扫码输入",
                width: 620,
                height: 700,
                image: d.qr || d.image || "",
                message: "手机和电视连接同一网络，扫码后在手机输入。",
                options: [],
                onClose: () => {
                    if (scanSession)
                        app.request('/api/v1/number-input', {
                            session: scanSession.id
                        }, null, function () {}, "DELETE");
                    scanSession = null;
                    scanTimer.stop();
                }
            });
            scanTimer.start();
        });
    }
    Timer {
        id: scanTimer
        interval: 1000
        repeat: true
        onTriggered: {
            if (!window.scanSession) {
                stop();
                return;
            }
            const s = window.scanSession;
            app.request('/api/v1/number-input', {
                session: s.id
            }, null, (d, e) => {
                if (window.scanSession !== s)
                    return;
                if (d.value) {
                    window.closePanel(() => s.done(String(d.value)));
                }
            });
        }
    }
    Timer {
        id: hideTimer
        interval: 5000
        readonly property bool eligible: window.opened && window.controlsVisible && !window.modals.length
            && !window.details && player.playbackState === MediaPlayer.PlayingState
            && !app.mediaLoading && !window.buffering && !playerChrome.interacting
        onEligibleChanged: if (eligible) restart(); else stop()
        onTriggered: if (eligible) window.controlsVisible = false
    }
    Timer {
        interval: 10000
        repeat: true
        running: runtime.ready && window.opened && player.playbackState === MediaPlayer.PlayingState
        onTriggered: window.save()
    }
    Timer {
        id: toastTimer
        interval: 3200
        onTriggered: window.toastMessage = ""
    }
    Store {
        id: app
        tracePerformance: runtime.probeEnabled && window.tracePerformance
        onLoadStage: stage => window.performanceMark(stage)
        onToast: message => {
            window.toastMessage = message;
            toastTimer.restart();
        }
        onSourceReady: resume => {
            window.pausedAt=0;window.pausedMediaError=false;
            window.performanceMark("source-ready");
            window.decodedFrames = 0;
            window.decodedPreviewId = "";
            window.decodedSize = Qt.size(0, 0);
            window.pendingSeek = resume;
            window.videoAlpha = 0;
            window.performanceMark("player-stop-begin");
            player.stop();
            window.performanceMark("player-stop-end");
            window.performanceMark("player-source-begin");
            player.source = app.mediaUrl;
            window.performanceMark("player-source-set");
            window.syncPlaying();
            window.performanceMark("player-sync-end");
        }
        onMediaFailed: if (window.opened && window.active)
            window.showPlaybackError()
        onBatchChanged: {
            if (homeLoader.item)
                homeLoader.item.selectedIndex = 0;
        }
    }
    Binding { target: dialogueAudio; property: "mix"; value: window.dialogueMix }
    Binding { target: dialogueAudio; property: "muted"; value: !window.opened && app.pref("muted", true) }
    Connections {
        target: dialogueAudio
        function onChanged() { if (dialogueAudio.error) app.toast(dialogueAudio.error); }
    }
    Navigation {
        id: nav
        canvas: canvas
        shell: window
    }
    Connections {
        target: app
        function onMediaLoadingChanged() {
            if (app.mediaLoading)
                player.pause();
        }
        function onLoadingChanged() {
            if (!app.loading && nav.layer === "page" && nav.current.endsWith("-loading"))
                Qt.callLater(() => window.enterPage(false));
        }
    }
    PhoneSearch { id: phoneSearch; shell: window; app: window.app; nav: window.navigation }
    Connections {
        target: runtime
        function onStartupChanged() { if (runtime.ready) Qt.callLater(() => window.focusSidebar()); }
    }

    function activePanelGeometry() {
        const panel = modalItems[modalItems.length - 1];
        if (!panel || !panel.spec || panel.pending)
            return null;
        return {x: panel.panelX, y: panel.panelY, w: panel.panelWidth, h: panel.panelHeight,
            anchor: panel.spec.anchor || null, pivotY: panel.verticalPosition.edge, compact: window.compact,
            documentLength: (panel.spec.licenseDocument || "").length, documentOffset: panel.documentOffset};
    }
    readonly property var featureState: runtime.probeEnabled ? ({materialReady: materialReady,
        phoneActive:phoneSearch.phoneSession!=="",phoneWanted:phoneSearch.phoneWanted,routeMemory:Object.keys(app.pref("playbackRouteMemory",{})).length,
        backend:runtime.mediaBackend,translated:runtime.translate("电脑鼠标软件自行车",runtime.locale),pauseAt:pausedAt,mediaMode:app.playInfo.mode||"",
        previewSelection:selectedPreviewId,previewDecoded:decodedPreviewId,previewBackdrop:homeBackdropBlend.committedId,
        previewOpacity:foregroundPreviewOpacity,previewBackdropMix:coverFade.running,
        previewPending:homeBackdropBlend.pendingId,previewJoint:homeBackdropBlend.jointReveal,
        previewHeld:homeBackdropBlend.held,previewHoldOpacity:homeBackdropBlend.holdOpacity,
        backdropBlurSpread:backdropBlurSpread,panelGeometry:activePanelGeometry(),directPoster:directPoster,
        homeFillTarget:homeLoader.item ? homeLoader.item.fillTarget : 0,homeHasMore:app.hasMore,
        windowedInput:runtime.windowedInput, offlineKey:app.offlineKey, offlineCount:runtime.offline.entries.length,
        offlineSeries:runtime.offline.entries.map(row => row.series_id),
        sidebarRowHeight:sidebarLayout.rowHeight,sidebarBottom:sidebarLayout.y + sidebarLayout.implicitHeight,
        sidebarHeight:sidebar.height,
        sidebarMorph:{shared:sharedPlaybackBack,phase:sidebarShape,response:sidebarPresentationMotion.response,x:sidebar.x,y:sidebar.y,w:sidebar.width,h:sidebar.height,
            opacity:sidebar.opacity,tabs:sidebarViewport.opacity,arrow:playerBack.opacity,
            backX:playerBack.x,backY:playerBack.y,diameter:playerBack.width,enabled:playerBack.enabled},
        cardMorphVideoMix:present.cardMorph ? present.videoMix : -1,
        sourceCoverOpacity:sourceCoverOpacity(sourceFace),listOpacity:1-navigationProgress,
        coverAboveList:present.coverInFront,
        returnAnchor:{x:trackedReturnRect.x,y:trackedReturnRect.y,w:trackedReturnRect.width,h:trackedReturnRect.height},
        playbackSpring:{value:presentationMotion.value,velocity:presentationMotion.velocity,
            response:presentationMotion.response,dampingRatio:presentationMotion.damping},
        coverHandoff:{t:present.t,spatial:present.spatialProgress,overlay:travellingCover.visible ? travellingCover.opacity : 0,
            x:present.x,y:present.y,w:present.width,h:present.height,radius:present.coverRadius},
        previewRightFeather:videoFeather.rightFeather,previewFeatherReveal:videoFeather.reveal,
        previewWarmHits:app.previewWarmHits,previewWarmReady:!!(app.previewWarm && app.previewWarm.data)}) : ({})
    function testAction(action, value) {
        if (action === "resetPlayback") {
            // Probe reset cannot wait synchronously for an animated dismissal.
            for (const panel of modalItems.slice().reverse()) finishClosePanel(panel);
            if (details) closeDetails();
            if (opened) leavePlayback();
            userPaused = false;
            firstFrameTimeout = 35000;
            app.cancelPrefetch();
            app.mediaGeneration++;
            if (app.mediaOwner) runtime.cancelScope(app.mediaOwner);
            app.mediaOwner = null;
            app.mediaLoading = true;
            player.stop();
            app.detailCache = {};
            app.playingItem = {};
            decodedFrames = 0;
            app.load("home", null, true);
        } else if (action === "observeVideo") {
            mediaController.observeFrameInterop();
        } else if (action === "pauseAge") {pausedAt=Date.now()-Number(value);pausedGeneration=app.mediaGeneration;pausedPosition=player.position;
        } else if (action === "seek") {
            const target = Number(value);
            if (testSeek===target) player.position=target;
            else testSeek=target;
        } else if (action === "section") {
            nav.noteInput();
            activateSection(value, true);
        }
        else if (action === "focus") {
            nav.noteInput();
            if (value.startsWith("player-") && opened && !modals.length && !details) wakeControls();
            const match = /^(modal-\d+)-option-(\d+)$/.exec(value);
            const panel = modalItems[modalItems.length-1];
            if (match && panel && panel.layerName===match[1] && panel.spec && panel.spec.virtualOptions)
                panel.focusOption(Number(match[2]));
            else nav.set(value);
        }
        else if (action === "key") {
            nav.key({
                key: Number(value)
            });
            nav.release({
                key: Number(value)
            });
        } else if (action === "search")
            app.search(value);
        else if (action === "details")
            openDetails();
        else if (action === "mode")
            app.setPref("glassMode", Number(value));
        else if (action === "locale")
            app.setPref("locale", value);
        else if (action === "audioMix")
            app.setPref("dialogueMix", Number(value));
        else if (action === "animations")
            app.setPref("animations", value === "true");
        else if (action === "backdropBlur" && runtime.probeEnabled) {
            const spread = Number(value);
            if (Number.isFinite(spread)) backdropBlurSpread = Math.max(0, Math.min(3, spread));
        }
    }
    FocusScope {
        id: canvas
        width: window.designWidth
        height: window.designHeight
        scale: Math.min(window.width / width, window.height / height)
        transformOrigin: Item.TopLeft
        x: (window.width - width * scale) / 2
        y: (window.height - height * scale) / 2
        focus: true
        Keys.onPressed: event => {
            nav.key(event);
            event.accepted = true;
        }
        Keys.onReleased: event => {
            nav.release(event);
            event.accepted = true;
        }
        Item {
            id: scene
            anchors.fill: parent
            Item {
                id: artwork
                anchors.fill: parent
                Rectangle {
                    anchors.fill: parent
                    color: window.opened || window.progress > 0 ? "black" : "#0a0a0a"
                }
                Item {
                    id: backgroundSource
                    width: 192
                    height: window.materialHeight
                    Image {
                        anchors.fill: parent
                        visible: !window.homePreviewScene
                        source: visible ? app.cover(app.playingItem) : ""
                        fillMode: Image.PreserveAspectCrop
                        asynchronous: true
                        retainWhileLoading: true
                        sourceSize.width: 192
                    }
                    Item {
                        id: homeBackdropBlend
                        anchors.fill: parent
                        visible: window.homePreviewScene
                        property int front: 0
                        property string committedId: ""
                        property string pendingId: ""
                        property bool capturing: false
                        property bool held: false
                        property real holdOpacity: 0
                        property bool jointReveal: false
                        property bool showWaiting: false
                        readonly property string wantedId: window.selectedPreviewId
                        readonly property bool matchingFrame: wantedId !== "" && window.decodedPreviewId === wantedId
                        readonly property bool waitingForFrame: committedId !== "" && !matchingFrame
                            && window.playbackRequested && !(app.mediaError && app.playingItem.series_id === wantedId)
                        function updateCover() {
                            if (!visible || !wantedId || coverFade.running) return;
                            if (wantedId === committedId) {
                                if (matchingFrame && held && app.playingItem.series_id === wantedId) release();
                                return;
                            }
                            const slot = covers.itemAt(1 - front);
                            if (!slot) return;
                            // Snapshot only the composed backdrop and feathered video,
                            // never the UI, and only once across an interrupted wait.
                            if (committedId && !held && !capturing) {
                                capturing = true;
                                heldArtwork.scheduleUpdate();
                            }
                            if (pendingId === wantedId) { coverReady(); return; }
                            pendingId = wantedId;
                            loadingHint.restart();
                            showWaiting = false;
                            const url = app.cover(window.homeBackdropItem);
                            if (String(slot.source) === String(url)) coverReady();
                            else slot.source = url;
                        }
                        function captured() {
                            if (!capturing || !visible) return;
                            capturing = false;
                            held = true;
                            holdOpacity = 1;
                            updateCover();
                        }
                        function coverReady() {
                            const slot = covers.itemAt(1 - front);
                            if (!visible || capturing || !slot || coverFade.running || !pendingId || pendingId !== wantedId) return;
                            if (slot.status === Image.Loading || waitingForFrame) return;
                            front = 1 - front;
                            committedId = pendingId;
                            loadingHint.stop();
                            showWaiting = false;
                            jointReveal = matchingFrame && held;
                            if (held && window.animations) coverFade.start();
                            else release();
                        }
                        function release() {
                            holdOpacity = 0;
                            held = false;
                            capturing = false;
                            jointReveal = false;
                            const changedAgain = pendingId !== "" && pendingId !== wantedId;
                            pendingId = "";
                            loadingHint.stop();
                            showWaiting = false;
                            if (changedAgain) Qt.callLater(updateCover);
                        }
                        onWantedIdChanged: updateCover()
                        onVisibleChanged: {
                            if (visible) updateCover();
                            else { coverFade.stop(); release(); }
                        }
                        // coverReady() can mutate committedId, one of this
                        // binding's inputs. Settle readiness before committing.
                        onWaitingForFrameChanged: if (!waitingForFrame) Qt.callLater(updateCover)
                        Timer {
                            id: loadingHint
                            interval: 750
                            onTriggered: homeBackdropBlend.showWaiting = homeBackdropBlend.pendingId === homeBackdropBlend.wantedId
                        }
                        NumberAnimation {
                            id: coverFade
                            target: homeBackdropBlend
                            property: "holdOpacity"
                            from: 1
                            to: 0
                            duration: 320
                            easing.type: Easing.InOutSine
                            onFinished: homeBackdropBlend.release()
                        }
                        Repeater {
                            id: covers
                            model: 2
                            onItemAdded: Qt.callLater(homeBackdropBlend.updateCover)
                            Image {
                                anchors.fill: parent
                                visible: index === homeBackdropBlend.front
                                fillMode: Image.PreserveAspectCrop
                                asynchronous: true
                                sourceSize.width: 192
                                onStatusChanged: if (index !== homeBackdropBlend.front && status !== Image.Loading)
                                    homeBackdropBlend.coverReady()
                            }
                        }
                    }
                }
                ShaderEffectSource {
                    id: bgSource
                    sourceItem: backgroundSource
                    hideSource: true
                    visible: false
                    live: background.visible
                    smooth: true
                    width: 192
                    height: window.materialHeight
                    textureSize: Qt.size(192, window.materialHeight)
                }
                Item {
                    id: background
                    anchors.fill: parent
                    readonly property bool portraitFill: window.portrait && app.pref("portraitBlur", false)
                    visible: opacity > .001 && (app.section === "home" || window.opened || window.progress > .001)
                    opacity: app.section === "home" ? (portraitFill ? 1 : 1 - present.t)
                        : portraitFill ? window.smooth((present.t - .68) / .32) : 0
                    BackdropBlur {
                        id: cachedPosterBlur
                        inputTexture: bgSource
                        inputSize: Qt.size(192, window.materialHeight)
                        spread: window.backdropBlurSpread
                        visible: false
                    }
                    ShaderEffect {
                        anchors.fill: parent
                        property var source: cachedPosterBlur
                        fragmentShader: "qrc:/shaders/texture.frag.qsb"
                    }
                }
                Rectangle {
                    anchors.fill: parent
                    color: "black"
                    opacity: .46 * background.opacity
                    visible: background.visible
                }
                // Capture the actual picture at low resolution on the bounded cadence; do
                // not run a second decoder or blur a 4K framebuffer.
                ShaderEffectSource {
                    id: videoBgA
                    sourceItem: video
                    sourceRect: videoBgB.sourceRect
                    width: 192
                    height: window.materialHeight
                    textureSize: Qt.size(192, window.materialHeight)
                    visible: false
                    live: false
                    smooth: true
                }
                ShaderEffectSource {
                    id: videoBgB
                    sourceItem: video
                    width: 192
                    height: window.materialHeight
                    textureSize: Qt.size(192, window.materialHeight)
                    visible: false
                    live: false
                    smooth: true
                    sourceRect: {
                        const r = video.contentRect;
                        if (r.width < 1 || r.height < 1)
                            return Qt.rect(0, 0, 1, 1);
                        const w = Math.min(r.width, r.height * window.designWidth / window.designHeight), h = w * window.designHeight / window.designWidth;
                        return Qt.rect(r.x + (r.width - w) / 2, r.y + (r.height - h) / 2, w, h);
                    }
                }
                BackdropBlur {
                    id: videoBlurA
                    inputTexture: videoBgA
                    inputSize: Qt.size(192, window.materialHeight)
                    smoothSampling: window.linearBlurSampling
                    spread: window.backdropBlurSpread
                    visible: false
                }
                BackdropBlur {
                    id: videoBlurB
                    inputTexture: videoBgB
                    inputSize: Qt.size(192, window.materialHeight)
                    smoothSampling: window.linearBlurSampling
                    spread: window.backdropBlurSpread
                    visible: false
                }
                Binding { target: player; property: "videoOutput"; value: video }
                Binding { target: player; property: "muted"; value: !window.opened && app.pref("muted", true) }
                QtObject {
                    id: playbackHelpers
                    function restorePosition() {
                        if (window.pendingSeek >= 0 && player.seekable && player.duration > 0 && player.playbackState === MediaPlayer.PlayingState && (player.mediaStatus === MediaPlayer.LoadedMedia || player.mediaStatus === MediaPlayer.BufferedMedia)) {
                            const target = Math.min(window.pendingSeek, Math.max(0, player.duration - 1));
                            if (Math.abs(player.position - target) < 1200) window.pendingSeek = -1;
                            else player.position = target;
                        }
                    }
                }
                Connections {
                    target: player
                    function onErrorOccurred(error, message) {
                        if (error === MediaPlayer.NoError || app.mediaLoading || String(player.source) !== app.mediaUrl) return;
                        if (!window.playbackRequested || !window.active) {window.pausedMediaError=true;return;}
                        const generation = app.mediaGeneration;
                        Qt.callLater(() => {
                            if (generation === app.mediaGeneration)
                                window.recoverPlayback("视频加载失败，请重试", error === MediaPlayer.FormatError || error === MediaPlayer.ResourceError);
                        });
                    }
                    function onPositionChanged(position) {
                        if (window.opened && window.active && player.playbackState === MediaPlayer.PlayingState && player.duration > 0)
                            app.prepareNext(player.duration - position);
                    }
                    function onSeekableChanged() { playbackHelpers.restorePosition(); }
                    function onPlaybackStateChanged() {
                        window.performanceMark("player-state-" + player.playbackState);
                        playbackHelpers.restorePosition();
                    }
                    function onDurationChanged() { playbackHelpers.restorePosition(); }
                    function onMediaStatusChanged() {
                        window.performanceMark("media-status-" + player.mediaStatus);
                        playbackHelpers.restorePosition();
                        if (player.mediaStatus === MediaPlayer.EndOfMedia)
                            window.ended();
                    }
                }
                Timer {
                    interval: 120
                    repeat: true
                    running: window.pendingSeek >= 0 && !app.mediaLoading && player.playbackState === MediaPlayer.PlayingState && player.seekable
                    onTriggered: playbackHelpers.restorePosition()
                }
                Connections {
                    target: video.videoSink
                    function onVideoFrameChanged() {
                        if (app.mediaLoading || app.mediaError)
                            return;
                        const size = runtime.videoPresentationSize(video.videoSink);
                        if (size.width < 1 || size.height < 1)
                            return;
                        const first = window.decodedFrames === 0;
                        if (first) window.performanceMark("first-frame-begin");
                        if (size.width !== window.decodedSize.width || size.height !== window.decodedSize.height)
                            window.decodedSize = size;
                        window.decodedFrames++;
                        if (first) window.decodedPreviewId = String(app.playingItem.series_id || "");
                        if (first || window.videoAlpha === 0)
                            window.videoAlpha = 1;
                        if (app.pendingFallback)
                            app.confirmCompatibleRoute(player.position, window.decodedFrames);
                        if (first) window.performanceMark("first-frame-end");
                    }
                }
                Loader {
                    id: detailLoader
                    anchors.fill: parent
                    active: window.details || window.detailPlaybackOrigin
                    visible: window.details
                    opacity: window.detailPlaybackOrigin ? 1 - window.navigationProgress : 1
                    z: window.detailPlaybackOrigin ? 0 : 20
                    sourceComponent: Component {
                        Rectangle {
                            color: "#101012"
                            DetailPage {
                                anchors.fill: parent
                                shell: window
                                app: window.app
                                nav: window.navigation
                            }
                        }
                    }
                }
                Item {
                    id: present
                    property real homeW: window.portrait ? Math.max(1, window.sourceVideoWidth) / Math.max(1, window.sourceVideoHeight) * window.designHeight * 1.2 : window.designWidth
                    property rect startRect: (window.fromHome || window.homePreviewScene) ? Qt.rect(window.designWidth - homeW, (window.designHeight - (window.portrait ? window.designHeight * 1.2 : window.designHeight)) / 2, homeW, window.portrait ? window.designHeight * 1.2 : window.designHeight) : window.trackedReturnRect
                    readonly property real t: Math.max(0, Math.min(1, window.displayProgress))
                    readonly property bool cardMorph: !window.fromHome && !window.homePreviewScene && t < 1
                    readonly property bool homeMorph: window.fromHome || window.homePreviewScene
                    readonly property bool coverInFront: window.coverMorphActive
                    readonly property real spatialProgress: coverInFront ? CoverHandoff.geometry(t) : t
                    readonly property real travellingWeight: coverInFront ? CoverHandoff.overlayOpacity(t) : 1
                    readonly property bool blurFeather: window.portrait && app.pref("portraitBlur", false)
                    readonly property bool compositeVideo: window.portrait && (blurFeather || t < 1)
                        || !window.portrait && !window.fromHome && t < 1
                    readonly property real coverRadius: homeMorph || !window.sourceFace ? 0
                        : Number(window.sourceFace.transitionRadius || 0) * (1 - spatialProgress)
                    readonly property real videoMix: window.videoAlpha * (homeMorph ? 1 : window.smooth((t - .38) / .52))
                    visible: (app.section === "home" && !window.details) || window.opened || window.displayProgress > .001
                    opacity: window.homePreviewScene ? window.homePreviewVideoOpacity : 1
                    x: startRect.x * (1 - spatialProgress)
                    y: startRect.y * (1 - spatialProgress)
                    width: startRect.width + (window.designWidth - startRect.width) * spatialProgress
                    height: startRect.height + (window.designHeight - startRect.height) * spatialProgress
                    ShaderEffect {
                        id: dynamicBackground
                        // A backdrop fills the scene, not the moving viewport.
                        // The home poster and video backdrop crossfade under one
                        // moving video edge; there is no second rectangular edge.
                        x: -present.x
                        y: -present.y
                        width: window.designWidth
                        height: window.designHeight
                        visible: window.portrait && window.videoAlpha > .001 && present.t > .001 && app.pref("portraitBlur", false)
                        opacity: window.smooth(app.section === "home" ? present.t : (present.t - .68) / .32)
                            * window.videoAlpha
                        property vector2d elementSize: Qt.vector2d(width, height)
                        property real cornerRadius: 0
                        property var source: videoBlurA
                        property var source2: videoBlurB
                        property real blendAmount: canvas.videoCaptureA ? canvas.videoBlend : 1 - canvas.videoBlend
                        fragmentShader: "qrc:/shaders/frame_mix.frag.qsb"
                    }
                    Item {
                        // Keep the poster and live picture together above the
                        // list for the entire card morph. The full-bleed
                        // backdrop remains in the artwork below the list.
                        parent: present.coverInFront ? landingCover : present
                        anchors.fill: parent
                        visible: present.visible
                        Image {
                            id: travellingCover
                            anchors.fill: parent
                            source: window.morphCover && (present.cardMorph ||
                                !present.homeMorph && window.morphSeries === String(app.playingItem.series_id))
                                ? window.morphCover : app.cover(app.playingItem)
                            fillMode: Image.PreserveAspectCrop
                            // The poster remains opaque under the shrinking video,
                            // rather than crossfading both against the black canvas.
                            opacity: present.cardMorph ? (1 - window.smooth((present.t - .72) / .28) * present.videoMix)
                                * present.travellingWeight
                                : 1 - present.videoMix
                            visible: present.visible && !window.homePreviewScene && opacity > .001
                            layer.enabled: !window.fromHome
                            layer.textureSize: Qt.size(360, 540)
                            layer.effect: ShaderEffect {
                                property var source
                                property vector2d elementSize: Qt.vector2d(present.width, present.height)
                                property real radius: present.coverRadius
                                property real intensity: (window.sourceFace && window.sourceFace.transitionHighlight !== undefined
                                    ? window.sourceFace.transitionHighlight : 0) * (1 - present.spatialProgress)
                                property real lightX: window.sourceFace && window.sourceFace.transitionLightX !== undefined
                                    ? window.sourceFace.transitionLightX : .5
                                property real imageAspect: 0
                                property real watchFraction: 0
                                fragmentShader: "qrc:/shaders/card.frag.qsb"
                            }
                        }
                        Item {
                            id: videoLayer
                            width: !window.portrait || !present.compositeVideo ? present.width : Math.max(1, window.sourceVideoWidth)
                            height: !window.portrait || !present.compositeVideo ? present.height : Math.max(1, window.sourceVideoHeight)
                            layer.enabled: present.compositeVideo && present.visible
                            visible: !layer.enabled
                            layer.textureSize: Qt.size(width, height)
                            Rectangle {
                                anchors.fill: parent
                                color: "black"
                                visible: !window.homePreviewScene && !present.cardMorph
                                    && (!window.portrait || !app.pref("portraitBlur", false))
                            }
                            VideoOutput {
                                id: video
                                anchors.fill: parent
                                fillMode: VideoOutput.PreserveAspectFit
                                opacity: window.homePreviewScene || present.cardMorph ? 1 : present.videoMix
                            }
                        }
                        ShaderEffect {
                            id: videoFeather
                            anchors.fill: parent
                            visible: present.compositeVideo
                            opacity: present.cardMorph ? present.videoMix : 1
                            property var source: visible ? videoLayer : null
                            property real reveal: present.blurFeather ? 0 : present.t
                            // Flush to the right in preview; add the right feather
                            // as the window moves away from the screen edge.
                            property real rightFeather: present.homeMorph ? window.smooth(present.t / .35) : 1
                            property real portrait: window.portrait ? 1 : 0
                            property vector2d elementSize: Qt.vector2d(width, height)
                            property real cornerRadius: present.coverRadius
                            property real nativeSampling: window.portrait ? 1 : 0
                            property real videoAspect: Math.max(1, window.sourceVideoWidth) / Math.max(1, window.sourceVideoHeight)
                            fragmentShader: "qrc:/shaders/preview.frag.qsb"
                        }
                    }
                }
            }
            ShaderEffectSource {
                id: heldArtwork
                sourceItem: artwork
                hideSource: false
                live: false
                visible: false
                smooth: true
                textureSize: Qt.size(Math.min(1600, artwork.width), Math.min(900, artwork.height))
                onScheduledUpdateCompleted: homeBackdropBlend.captured()
            }
            ShaderEffect {
                anchors.fill: artwork
                visible: window.homePreviewScene && (homeBackdropBlend.capturing || homeBackdropBlend.held)
                // Keep a render consumer for the scheduled one-shot texture
                // update even before the captured frame is presented.
                opacity: homeBackdropBlend.capturing ? .001 : homeBackdropBlend.holdOpacity
                property var source: visible ? heldArtwork : null
                fragmentShader: "qrc:/shaders/texture.frag.qsb"
            }
            Loader {
                id: homeLoader
                property bool retained: false
                visible: app.section === "home" && !window.details
                enabled: visible
                asynchronous: window.asynchronousPages
                onLoaded: { retained = true; window.pageLoaded(); }
                onStatusChanged: window.performanceMark("home-loader-" + status)
                anchors.fill: parent
                active: app.section === "home" || window.retainCorePages && retained
                sourceComponent: Component {
                    HomePage {
                        shell: window
                        app: window.app
                        nav: window.navigation
                    }
                }
            }
            Loader {
                id: pageLoader
                // The detail route owns the returned scene. The underlying
                // catalog must not paint over it while its hero is landing.
                visible: !window.details
                asynchronous: window.asynchronousCatalog
                onLoaded: {
                    // An incubated Catalog may complete before Loader.item is
                    // exposed; commit the existing data once ownership is set.
                    if (item && item.requestResultsSync) item.requestResultsSync();
                    window.pageLoaded();
                }
                onStatusChanged: window.performanceMark("page-loader-" + status)
                x: window.contentLeft
                y: 0
                width: window.designWidth - x - 64
                height: window.designHeight
                active: app.section !== "home" && app.section !== "settings"
                opacity: 1 - window.navigationProgress
                sourceComponent: app.section === "account" ? accountPage : app.section === "downloads" ? downloadsPage : catalogPage
            }
            Loader {
                id: settingsLoader
                property bool retained: false
                x: window.contentLeft
                y: 0
                width: window.designWidth - x - 64
                height: window.designHeight
                visible: app.section === "settings"
                enabled: visible
                opacity: 1 - window.navigationProgress
                active: app.section === "settings" || window.retainCorePages && retained
                asynchronous: window.asynchronousPages
                sourceComponent: settingsPage
                onLoaded: { retained = true; window.pageLoaded(); }
                onVisibleChanged: if (!visible && item) item.resetPage()
            }
            Component {
                id: downloadsPage
                DownloadsPage { shell: window; app: window.app; nav: window.navigation }
            }
            Component {
                id: catalogPage
                CatalogPage {
                    shell: window
                    app: window.app
                    nav: window.navigation
                }
            }
            Component {
                id: settingsPage
                Item {
                    property alias offset: settingsContent.offset
                    function resetPage() { settingsContent.resetScroll(); }
                    SettingsPage {
                        id: settingsContent
                        width: parent.width
                        height: parent.height
                        shell: window
                        app: window.app
                        nav: window.navigation
                    }
                }
            }
            Component {
                id: accountPage
                AccountPage {
                    shell: window
                    app: window.app
                    nav: window.navigation
                }
            }
            Item {
                id: landingCover
                x: present.x
                y: present.y
                width: present.width
                height: present.height
                z: 21
            }
        }
        ShaderEffectSource {
            id: sampleA
            property bool captured: false
            onScheduledUpdateCompleted: captured = true
            sourceItem: scene
            width: 192
            height: window.materialHeight
            textureSize: Qt.size(192, window.materialHeight)
            visible: false
            live: false
            smooth: true
        }
        ShaderEffectSource {
            id: sampleB
            property bool captured: false
            onScheduledUpdateCompleted: captured = true
            sourceItem: scene
            width: 192
            height: window.materialHeight
            textureSize: Qt.size(192, window.materialHeight)
            visible: false
            live: false
            smooth: true
        }
        CaptureTrace { captured: sampleA }
        CaptureTrace { captured: sampleB }
        CaptureTrace { captured: videoBgA; isVideo: true }
        CaptureTrace { captured: videoBgB; isVideo: true }
        property bool captureA: true
        property real blend: 1
        property bool videoCaptureA: true
        property real videoBlend: 1
        MultiEffect {
            id: controlA
            source: sampleA
            width: 192
            height: window.materialHeight
            visible: false
            layer.enabled: true
            layer.smooth: window.linearBlurSampling
            blurEnabled: true
            blurMax: 8
            blur: .18
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: controlB
            source: sampleB
            width: 192
            height: window.materialHeight
            visible: false
            layer.enabled: true
            layer.smooth: window.linearBlurSampling
            blurEnabled: true
            blurMax: 8
            blur: .18
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: panelA
            source: sampleA
            width: 192
            height: window.materialHeight
            visible: false
            layer.enabled: true
            layer.smooth: window.linearBlurSampling
            blurEnabled: true
            blurMax: 8
            blur: .28
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: panelB
            source: sampleB
            width: 192
            height: window.materialHeight
            visible: false
            layer.enabled: true
            layer.smooth: window.linearBlurSampling
            blurEnabled: true
            blurMax: 8
            blur: .28
            autoPaddingEnabled: false
        }
        NumberAnimation {
            id: videoBlendAnim
            target: canvas
            property: "videoBlend"
            from: 0
            to: 1
            duration: window.videoBackdropFade
        }
        Timer {
            interval: window.phaseAlignedBackdrop ? Math.min(16, window.videoBackdropInterval) : window.videoBackdropInterval
            repeat: true
            onRunningChanged: window.nextBackdropDue = 0
            // A paused seek can deliver a new frame too. Capture it once, then
            // stop again instead of polling the same paused picture forever.
            running: dynamicBackground.visible && window.active && (player.playbackState === MediaPlayer.PlayingState
                || window.refreshPausedBackdrop && !app.mediaLoading && !app.mediaError && window.decodedFrames > 0
                    && (window.lastBackdropGeneration !== app.mediaGeneration || window.lastBackdropFrame !== window.decodedFrames))
            triggeredOnStart: true
            onTriggered: {
                const captureNow = Date.now();
                // Poll within one display tick, but keep a phase-anchored
                // 30 Hz capture budget. Relative 33 ms timer restarts can alias
                // with GUI/video delivery and skip an available decoded frame.
                if (window.phaseAlignedBackdrop) {
                    const now = captureNow, budget = Math.max(1, window.videoBackdropInterval);
                    if (!window.nextBackdropDue || Math.abs(now - window.nextBackdropDue) > budget * 2)
                        window.nextBackdropDue = now;
                    if (now < window.nextBackdropDue - Math.min(3, budget * .1)) return;
                    if (now >= window.lastBackdropScheduledAt && now - window.lastBackdropScheduledAt < window.backdropMinGap) return;
                }
                if (window.lastBackdropGeneration === app.mediaGeneration && window.lastBackdropFrame === window.decodedFrames) return;
                if (window.phaseAlignedBackdrop) window.nextBackdropDue += Math.max(1, window.videoBackdropInterval);
                window.lastBackdropScheduledAt = captureNow;
                const newSource = window.lastBackdropGeneration !== app.mediaGeneration;
                window.lastBackdropGeneration = app.mediaGeneration;
                window.lastBackdropFrame = window.decodedFrames;
                if (runtime.probeEnabled && window.tracePerformance) {
                    const capturedAt = captureNow;
                    if (videoBlendAnim.running && canvas.videoBlend < .999) window.backdropBlendInterruptions++;
                    // Running alone includes animation-clock update ordering;
                    // also count captures genuinely closer than the fade time.
                    if (window.lastBackdropCaptureAt > 0 && capturedAt - window.lastBackdropCaptureAt < window.videoBackdropFade)
                        window.backdropShortFades++;
                    window.lastBackdropCaptureAt = capturedAt;
                }
                window.videoBackdropCaptures++;
                if (newSource) {
                    // Never interpolate with a retained frame of the previous title.
                    videoBlendAnim.stop();
                    canvas.videoBlend = 1;
                    videoBgA.scheduleUpdate();
                    videoBgB.scheduleUpdate();
                    return;
                }
                canvas.videoCaptureA = !canvas.videoCaptureA;
                if (canvas.videoCaptureA)
                    videoBgA.scheduleUpdate();
                else
                    videoBgB.scheduleUpdate();
                videoBlendAnim.restart();
            }
        }
        NumberAnimation {
            id: blendAnim
            target: canvas
            property: "blend"
            from: 0
            to: 1
            duration: Math.round(window.materialInterval * 2 / 3)
        }
        Timer {
            id: materialCapture
            interval: window.materialInterval
            repeat: true
            running: window.frosted && runtime.ready && window.active && window.materialCaptureNeeded
            onRunningChanged: if (running) {
                // Keep the last valid material visible while the two buffers
                // refresh. On cold start Surface uses a neutral glass base.
                blendAnim.stop();
                canvas.blend = 1;
                sampleA.scheduleUpdate();
                sampleB.scheduleUpdate();
                window.materialCaptures += 2;
            }
            onTriggered: {
                window.materialCaptures++;
                canvas.captureA = !canvas.captureA;
                if (canvas.captureA)
                    sampleA.scheduleUpdate();
                else
                    sampleB.scheduleUpdate();
                blendAnim.restart();
            }
        }
        Loader {
            anchors.fill: parent
            active: homeLoader.item !== null && (app.section === "home" || window.retainCorePages)
            visible: app.section === "home"
            enabled: visible
            sourceComponent: Component {
                HomeChrome {
                    shell: window
                    app: window.app
                    nav: window.navigation
                    view: homeLoader.item
                }
            }
        }
        // One material shape for the whole handoff; it does not slide out
        // or lay a second glass button over the rail.
        Item {
            id: sidebar
            x: window.sidebarLeft + (window.playbackBackX - window.sidebarLeft) * window.sidebarShape
            y: 60 + (window.playbackBackY - 60) * window.sidebarShape
            width: window.sidebarRestWidth + (window.playbackBackDiameter - window.sidebarRestWidth) * window.sidebarShape
            height: restHeight + (window.playbackBackDiameter - restHeight) * window.sidebarShape
            readonly property real inset: 13
            readonly property real restHeight: sidebarLayout.implicitHeight + 2 * inset
            readonly property real cornerRadius: (window.sidebarDiameter
                + (window.playbackBackDiameter - window.sidebarDiameter) * window.sidebarShape) / 2
            readonly property real maximumHeight: window.designHeight - 120
            z: 10
            opacity: 1 - window.smooth((window.sidebarShape - .70) / .30)
                * (1 - (window.opened ? playerChrome.shown : window.backVisibilityAtExit))
            visible: !window.details && opacity > .001
                && (window.sharedPlaybackBack || !window.hideSidebarInPlayback || window.progress <= .001)
            Surface {
                id: sidebarSurface
                anchors.fill: parent
                sceneWidth: window.designWidth
                sceneHeight: window.designHeight
                cornerRadius: sidebar.cornerRadius
                sourceTexture: panelA
                sourceTexture2: panelB
                materialMix: window.materialWeight
                sampleReady: window.materialReady
                sampleScene: window.canvas
                frosted: window.frosted
                stateLayers: window.sharedPlaybackBack
                    ? Qt.vector2d(playerBack.tint[0] * playerBack.opacity, playerBack.tint[1] * playerBack.opacity)
                    : Qt.vector2d(0, 0)
            }
            Item {
                id: sidebarViewport
                anchors.fill: parent
                clip: window.sidebarShape > .001
                opacity: 1 - window.smooth(window.sidebarShape / .48)
                visible: opacity > .001
                enabled: !window.opened || !window.hideSidebarInPlayback
                transform: Translate { y: -22 * window.sidebarShape }
                Column {
                    id: sidebarLayout
                    // Size the rows against the screen, not the outer shell:
                    // the shell itself follows the actual content height.
                    readonly property real availableHeight: Math.max(0, sidebar.maximumHeight - 2 * sidebar.inset)
                    readonly property real innerDiameter: window.sidebarDiameter - 2 * sidebar.inset
                    readonly property real headerHeight: Math.min(84, availableHeight * .12)
                    readonly property real dividerHeight: Math.min(22, availableHeight * .035)
                    readonly property real rowHeight: Math.max(1, Math.min(innerDiameter,
                        (availableHeight - headerHeight - dividerHeight - spacing * app.sections.length) / app.sections.length))
                    x: sidebar.inset
                    y: sidebar.inset
                    width: window.sidebarRestWidth - 2 * sidebar.inset
                    spacing: Math.min(6, availableHeight * .008)
                    Item {
                        width: parent.width
                        height: sidebarLayout.headerHeight
                        Rectangle {
                            x: (sidebarLayout.innerDiameter - width) / 2
                            anchors.verticalCenter: parent.verticalCenter
                            width: Math.min(48, parent.height)
                            height: width
                            radius: width / 2
                            color: "#26ffffff"
                            border.color: "#42ffffff"
                            border.width: .7
                            Image {
                                anchors.centerIn: parent
                                width: parent.width * .55
                                height: width
                                source: "assets/sidebar-play.svg"
                            }
                        }
                        UiText {
                            x: 84
                            anchors.verticalCenter: parent.verticalCenter
                            opacity: Math.max(0, Math.min(1, window.sidebarProgress))
                            rawText: "红果短剧"
                            font.pixelSize: 27
                            font.weight: Font.Bold
                            color: "#f1f1f3"
                        }
                    }
                    Repeater {
                        model: app.sidebarItems
                        delegate: Item {
                            required property var modelData
                            required property int index
                            width: sidebarLayout.width
                            height: sidebarLayout.rowHeight + (modelData.id === "account" ? sidebarLayout.dividerHeight : 0)
                            Rectangle {
                                visible: modelData.id === "account"
                                x: 0
                                y: sidebarLayout.dividerHeight / 2
                                width: parent.width
                                height: 1
                                color: "#14ffffff"
                            }
                            Action {
                                y: modelData.id === "account" ? sidebarLayout.dividerHeight : 0
                                // Keep a circle even if a short viewport compresses the rows.
                                x: (sidebarLayout.innerDiameter - height) / 2
                                width: parent.width - 2 * x
                                height: sidebarLayout.rowHeight
                                radius: height / 2
                                nav: window.navigation
                                shell: window
                                navId: "side-" + modelData.id
                                accessibleLabel: modelData.label
                                navLayer: "sidebar"
                                navOrder: index
                                text: ""
                                segment: true
                                blendSurface: sidebarSurface
                                selected: app.section === modelData.id
                                onClicked: window.activateSection(modelData.id, true)
                                ControlGlyph {
                                    dark: parent.darkInk
                                    x: (parent.height - width) / 2
                                    y: (parent.height - height) / 2
                                    width: Math.min(35, parent.height * .55)
                                    height: width
                                    source: Qt.resolvedUrl("assets/sidebar-" + modelData.icon + ".svg")
                                }
                                UiText {
                                    x: 84
                                    anchors.verticalCenter: parent.verticalCenter
                                    opacity: Math.max(0, Math.min(1, window.sidebarProgress))
                                    rawText: modelData.label
                                    font.pixelSize: 27
                                    color: parent.foreground
                                }
                            }
                        }
                    }
                }
            }
        }
        Action {
            id: playerBack
            z: 11
            nav: window.navigation
            shell: window
            navId: "player-back"
            navLayer: "player"
            navOrder: 0
            accessibleLabel: "返回"
            icon: "back"
            iconSize: 32
            focusIconScale: 1.2
            focusScale: 1
            pressScale: 1
            showFocusShadow: false
            // In the shared case the Action is only the arrow and hit area.
            // Its focus tint is applied to sidebarSurface, not another plate.
            segment: window.sharedPlaybackBack
            width: window.playbackBackDiameter
            height: width
            x: window.sharedPlaybackBack ? sidebar.x + (sidebar.width - width) / 2 : window.playbackBackX
            y: window.sharedPlaybackBack ? sidebar.y : window.playbackBackY
            opacity: window.sharedPlaybackBack
                ? sidebar.opacity * window.smooth((window.sidebarShape - .20) / .46)
                : playerChrome.shown * window.progress
            visible: !window.details && opacity > .001
            enabled: window.opened && window.controlsVisible
            onClicked: window.leavePlayback()
            direction: function (key) {
                if (key === Qt.Key_Down) {
                    nav.set("player-center");
                    return true;
                }
                return key === Qt.Key_Up || key === Qt.Key_Left || key === Qt.Key_Right;
            }
        }
        Danmaku {
            anchors.fill: parent
            visible: window.danmaku && window.opened && !app.offlineKey
            shell: window
            app: window.app
        }
        Item {
            anchors.fill: parent
            z: 1
            visible: runtime.windowedInput && window.opened && !window.details
                && !window.controlsVisible && !window.modals.length
            TapHandler {
                gesturePolicy: TapHandler.ReleaseWithinBounds
                onTapped: window.wakeControls()
            }
        }
        PlayerChrome {
            id: playerChrome
            anchors.fill: parent
            shell: window
            app: window.app
            nav: window.navigation
        }

        Component {
            id: panelComponent
            Panel {}
        }
        Rectangle {
            visible: window.toastMessage !== ""
            z: 40
            anchors.horizontalCenter: parent.horizontalCenter
            y: 960
            width: Math.min(1500, toastText.implicitWidth + 64)
            height: 70
            radius: 35
            color: "#ee252525"
            UiText {
                id: toastText
                anchors.centerIn: parent
                rawText: window.toastMessage
                color: "#f1f1f3"
                font.pixelSize: 21
            }
        }
        Rectangle {
            anchors.fill: parent
            visible: !runtime.ready
            z: 50
            color: "#101012"
            Column {
                anchors.centerIn: parent
                spacing: 28
                BusyIndicator {
                    anchors.horizontalCenter: parent.horizontalCenter
                    running: !runtime.startupError
                    visible: running
                }
                UiText {
                    rawText: runtime.startupError || "正在启动"
                    font.pixelSize: 24
                    color: "#f1f1f3"
                }
                Action {
                    visible: !!runtime.startupError
                    nav: window.navigation
                    shell: window
                    navId: "startup-retry"
                    navLayer: "startup"
                    text: "重试"
                    onClicked: runtime.start()
                }
            }
        }
    }
    Component.onCompleted: {
        runtime.springClock = springClock;
        dialogueAudio.attach(player);
        nav.layer = "startup";
        runtime.start();
    }
    Loader {
        id: morphTracker
        active: window.sourceFace !== null && !window.fromHome
        sourceComponent: Item {
            id: morphAnchor
            readonly property var coordinates: runtime.trackMaterialCoordinates(window.sourceFace, canvas, morphAnchor)
        }
    }
    Timer {
        id: firstFrameDeadline
        interval: window.firstFrameTimeout
        running: window.active && window.playbackRequested && !app.mediaLoading
            && !app.mediaError && window.decodedFrames === 0 && app.mediaUrl !== ""
            && String(player.source) === app.mediaUrl
        onTriggered: window.recoverPlayback("视频首帧加载超时，请重试", true)
    }
    onActiveChanged: {
        performanceMark(active ? "window-active" : "window-inactive");
        if (!active) {
            save();
            rememberPause();player.pause();
        } else if (runtime.ready) {
            if (pendingEnd) { pendingEnd = false; ended(); return; }
            if (playbackRequested && !app.mediaLoading && (app.mediaError || player.error !== MediaPlayer.NoError) && app.playingItem.series_id) {
                const generation = app.mediaGeneration;
                Qt.callLater(() => {
                    if (window.active && window.playbackRequested && !app.mediaLoading && generation === app.mediaGeneration)
                        app.play(app.playingItem, app.episode, player.position, true);
                });
            } else
                syncPlaying();
        }
    }
    onClosing: save()
}
