import QtQuick
import "../Ranking.js" as Rank

ScrollPage {
    id: page
    property var nav
    property var shell
    property var app
    property bool filtersOpen: false
    property int focusedCardIndex: 0
    property int requestedIndex: -1
    property int morphIndex: -1
    Connections {
        target: page.shell
        function onSourceFaceChanged() { page.morphIndex = shell.sourceFace ? page.focusedCardIndex : -1; }
    }
    // Wheel/touch scrolling does not necessarily move the remote focus.
    Timer {
        interval: 16
        running: page.visible && !page.holdingGrid && !page.committingGrid && !app.loading
            && (app.section === "history" || app.section === "favorites") && app.hasMore
            && page.resultItems.length > 0 && page.visibleGridBottom + page.gridStride >= results.height
        onTriggered: app.more()
    }
    property int residentCount: 0
    property bool resultsReady: false
    // A retained hidden header must not rebuild its repeaters from another
    // route's response. Publish the owning schema only when that route commits.
    property var browseSchema: ({})
    property var calendarSchema: ({})
    property var rankSchema: ({})
    property var rankFilters: ({})
    function commitHeaderSchema() {
        if (!shell.retainHeaderSchemas) return;
        if (app.section === "browse") browseSchema = app.schema;
        else if (app.section === "latest") calendarSchema = app.schema;
        else if (app.section === "rank") { rankSchema = app.schema; rankFilters = app.filters; }
    }
    readonly property var shownBrowseSchema: shell.retainHeaderSchemas ? browseSchema : app.schema
    readonly property var shownCalendarSchema: shell.retainHeaderSchemas ? calendarSchema : app.schema
    readonly property var shownRankSchema: shell.retainHeaderSchemas ? rankSchema : app.schema
    readonly property var shownRankFilters: shell.retainHeaderSchemas ? rankFilters : app.filters
    property bool holdingGrid: false
    property bool havePinnedLayers: false
    property bool committingGrid: false
    property var heldItems: []
    function heldLayerCount() {
        let count = 0;
        for (let i = 0; i < resultSlots.count; ++i) {
            const slot = resultSlots.itemAt(i);
            const poster = slot && slot.item;
            if (poster && poster.holdLayer) count++;
        }
        return count;
    }
    function releaseResultLayers() {
        if (!havePinnedLayers) return;
        for (let i = 0; i < resultSlots.count; ++i) {
            const slot = resultSlots.itemAt(i);
            const poster = slot && slot.item;
            if (poster && poster.holdLayer !== undefined) poster.holdLayer = false;
        }
        havePinnedLayers = false;
    }
    function prepareResults(target, filters) {
        if (!shell.isCatalogPage(page)) return;
        shell.performanceMark("catalog-prepare-begin");
        releaseResultLayers();
        const grid = ["browse", "latest", "history", "favorites", "follows"].indexOf(target) >= 0
            && !(target === "latest" && filters.view === "calendar")
            && !(target === "follows" && filters.view === "reservations" && filters.mode !== "online");
        if (shell.reuseGridSlots && !rowLayout && !radar && grid && resultKeys.count) {
            heldItems = resultItems;
            // Keep already-visible layer allocations, but freeze their contents
            // while the old result set is hidden. Unloaded slots stay unloaded.
            if (shell.pinGridLayers)
                for (let i = 0; i < resultSlots.count; ++i) {
                    const slot = resultSlots.itemAt(i);
                    const poster = slot && slot.item;
                    if (poster && poster.holdLayer !== undefined) {
                        poster.holdLayer = poster.hasPosterLayer;
                        if (poster.holdLayer) { havePinnedLayers = true; shell.catalogLayerPins++; }
                    }
                }
            holdingGrid = true;
        } else {
            holdingGrid = false;
            heldItems = [];
        }
        shell.performanceMark("catalog-prepare-end");
    }
    function commitResults(appendFrom) {
        if (!shell.isCatalogPage(page)) return;
        if (!holdingGrid) { requestResultsSync(appendFrom); return; }
        // Keep current loaders fixed while the new header and viewport settle.
        // Old content is hidden for the entire request, never shown as new data.
        shell.performanceMark("catalog-commit-begin");
        committingGrid = true;
        shell.performanceMark("catalog-commit-pinned");
        holdingGrid = false;
        shell.performanceMark("catalog-commit-published");
        body.forceLayout();
        shell.performanceMark("catalog-commit-layout");
        syncResults(shell.reuseGridSlots && !rowLayout && !radar);
        shell.performanceMark("catalog-commit-synced");
        committingGrid = false;
        releaseResultLayers();
        shell.performanceMark("catalog-commit-unpinned");
        heldItems = [];
        shell.performanceMark("catalog-commit-end");
    }
    ListModel { id: resultKeys }
    function requestResultsSync(appendFrom) {
        if (!resultsReady || committingGrid || holdingGrid || !shell.isCatalogPage(page)) return;
        // Store commits after both items and schema bindings have settled.
        // resultItemsChanged alone still observes the previous results height.
        if (gridVirtualized && resultItems.length && !resultKeys.count)
            body.forceLayout();
        syncResults(false, appendFrom);
    }
    function syncResults(reuseSlots, appendFrom) {
        if (!resultsReady) return;
        // Preserve the existing loaders, images and morph anchors on append.
        // Only primitive identities go in ListModel; live row data stays in
        // resultItems so metadata updates do not need nested model conversion.
        const items = resultItems;
        shell.performanceMark("catalog-sync-begin-" + items.length + "-created-" + shell.catalogCreates);
        let prefix = 0;
        if (reuseSlots) {
            prefix = Math.min(resultKeys.count, items.length);
            for (let i = 0; i < prefix; ++i)
                resultKeys.setProperty(i, "seriesKey", resultKey(items[i], i));
        } else if (shell.retainCatalogItems && appendFrom === resultKeys.count && appendFrom <= items.length) {
            prefix = appendFrom;
        } else if (shell.retainCatalogItems) {
            while (prefix < resultKeys.count && prefix < items.length
                   && resultKeys.get(prefix).seriesKey === resultKey(items[prefix], prefix))
                ++prefix;
        }
        if (prefix < resultKeys.count) {
            // Removed Repeater delegates can live until deferred deletion.
            // Stop their loaders before a route change can retarget their
            // components. Only the discarded suffix loses its active binding.
            for (let i = prefix; i < resultKeys.count; ++i) {
                const obsolete = resultSlots.itemAt(i);
                if (obsolete) obsolete.active = false;
            }
            resultKeys.remove(prefix, resultKeys.count - prefix);
        }
        for (let i = prefix; i < items.length; ++i)
            resultKeys.append({seriesKey: resultKey(items[i], i)});
        shell.performanceMark("catalog-sync-end-" + items.length + "-created-" + shell.catalogCreates);
    }
    function resultKey(item, index) {
        return String(item.series_id || item.id || item.actor_id || "item-" + index);
    }
    Component.onCompleted: {
        resultsReady = true;
        commitHeaderSchema();
        if (resultItems.length) Qt.callLater(requestResultsSync);
    }
    onResultItemsChanged: if (!resultItems.length || radar) requestResultsSync()
    Connections {
        target: page.app
        function onSectionChanged() { if (!shell.isCatalogPage(page)) page.releaseResultLayers(); }
        function onPageWillLoad(target, nextFilters) { page.prepareResults(target, nextFilters); }
        function onPageCommitted(appendFrom) {
            shell.performanceMark("catalog-header-begin");
            if (appendFrom < 0) page.commitHeaderSchema();
            shell.performanceMark("catalog-header-end");
            if (!page.radar) page.commitResults(appendFrom);
        }
    }
    Connections {
        target: page.shell
        function onRetainHeaderSchemasChanged() { page.commitHeaderSchema(); }
        function onRetainCatalogItemsChanged() { page.requestResultsSync(); }
        function onVirtualCatalogGridChanged() { page.requestResultsSync(); }
    }
    function materializeTarget(key) {
        const match = /^(?:catalog-card|rank-play|rank-detail)-(\d+)$/.exec(key);
        if (!match) return;
        const index = Number(match[1]);
        const slot = resultSlots.itemAt(index);
        if (!slot) return;
        requestedIndex = index;
        // Reading active evaluates the dirty residency binding before find()
        // searches the newly registered controls. Explicit jumps are immediate.
        if (slot.active) slot.asynchronous = false;
    }
    Connections {
        target: page.nav
        function onCurrentChanged() {
            const match = /^(?:catalog-card|rank-play|rank-detail)-(\d+)$/.exec(nav.current);
            if (match) page.focusedCardIndex = Number(match[1]);
        }
    }
    property string route: app.section
    onRouteChanged: {
        filtersOpen = false;
        if (shell && shell.resetCatalogScroll) resetScroll();
        else offset = 0;
        radar = false;
    }
    property string rankCategory: "all"
    property bool radar: false
    property var radarData: ({})
    property bool radarLoading: false
    property string radarError: ""
    property string radarKind: "hot"
    property string growthMetric: "d_hot"
    property string radarType: "all"
    property bool growth: false
    property string hotBoard: ""
    readonly property var searchBoards: app.discovery.boards || []
    readonly property var selectedBoard: searchBoards.find(x => x.id === hotBoard) || searchBoards[0] || {}
    property string view: ""
    property var selectedRanks: (page.shownRankSchema.ranks || []).find(x => String(x.id) === String(page.shownRankFilters.rank || "all")) || (page.shownRankSchema.ranks || [])[0] || {}
    property var subRank: (selectedRanks.children || []).find(x => String(x.id) === String(page.shownRankFilters.rank_sub)) || (selectedRanks.children || [])[0] || {}
    readonly property bool ranked: app.section === "rank"
    readonly property bool publication: app.section === "latest" && app.filters.view === "calendar" || app.section === "follows" && app.filters.view === "reservations" && app.filters.mode !== "online"
    readonly property bool rowLayout: ranked || publication
    readonly property bool officialRank: ranked && !radar
    readonly property var rankLayout: Rank.layout(width)
    readonly property bool narrowRank: rankLayout.narrow
    readonly property bool shortRank: officialRank && height < 540
    readonly property real rankRail: rankLayout.rail
    readonly property real rankCardWidth: rankLayout.cardWidth
    readonly property real rankHeaderWidth: officialRank ? rankLayout.groupWidth : width
    readonly property real rankInset: officialRank ? rankLayout.inset : 0
    readonly property real rankGap: shortRank ? 12 : 24
    // The sticky backdrop must end before the next header's focus halo.
    // At rest, the following header starts one Column spacing below it.
    readonly property real rankFocusClearance: 12
    readonly property real rankCardHeight: shortRank ? 132 : narrowRank ? 148 : 156
    readonly property real rankStride: rankCardHeight + (shortRank ? 14 : 18)
    readonly property real rowStride: radar ? 60 : publication ? 174 : rankStride
    readonly property int activeRankGroup: Math.max(0, (shownRankSchema.ranks || []).findIndex(r => r.id === selectedRanks.id))
    readonly property int activeRankCategory: Math.max(0, (selectedRanks.children || []).findIndex(r => r.id === subRank.id))
    readonly property bool gridVirtualized: !rowLayout && shell.virtualCatalog && shell.virtualCatalogGrid
    readonly property int columns: Math.max(2, Math.min(8, Math.floor((shell.designWidth - shell.contentLeft - 80) / 248)))
    // Quantize the live viewport, not its destination: scrolling should not
    // evict covers still on screen. Rank rows and grids retain one row
    // above/below the viewport; other list layouts retain their old budget.
    readonly property real gridStride: cardWidth * 1.5 + 124
    // Promotion changes only at visible row boundaries, not on every Spring
    // tick for every logical slot. Include the cover's focus/shadow overhang.
    readonly property real visibleGridTop: Math.floor((renderedOffset - topPadding - results.y - 32) / gridStride) * gridStride
    readonly property real visibleGridBottom: Math.ceil((renderedOffset - topPadding - results.y + height + 32) / gridStride) * gridStride
    readonly property bool compactRank: ranked && !radar && shell.compactRankOverscan
    readonly property real residentTop: compactRank
        ? Math.floor((renderedOffset - topPadding - results.y) / rankStride) * rankStride - rankStride
        : gridVirtualized
        ? Math.floor((renderedOffset - topPadding - results.y) / gridStride) * gridStride - gridStride
        : Math.floor((renderedOffset - topPadding - results.y) / 200) * 200 - height
    readonly property real residentBottom: compactRank
        ? Math.ceil((renderedOffset - topPadding - results.y + height) / rankStride) * rankStride + rankStride
        : gridVirtualized
        ? Math.ceil((renderedOffset - topPadding - results.y + height) / gridStride) * gridStride + gridStride
        : residentTop + height * 3 + 200
    readonly property real cardWidth: (width - (columns - 1) * 26) / columns
    readonly property var resultItems: {
        if (!radar)
            return holdingGrid ? heldItems : app.items;
        const all = (radarData.growth || {}).items || [];
        if (growth)
            return all.filter(x => radarType === "all" || x.type === radarType).sort((a, b) => Number(b[growthMetric] || 0) - Number(a[growthMetric] || 0));
        const byId = {};
        for (const d of all)
            byId[d.id] = d;
        return (((radarData.ranks || {})[radarKind] || {}).items || radarData.items || []).map(x => Object.assign({}, byId[x.id] || {}, x, {
                series_id: String(x.id || x.series_id)
            }));
    }
    animations: shell.animations
    topPadding: page.shortRank ? 40 : 78
    spacing: 20
    includeTopPaddingInScroll: page.officialRank
    revealTopMargin: page.ranked ? rankHeader.height + (page.officialRank ? page.topPadding + (page.shortRank ? 14 : 26) : 60) : 40
    function rankResultKey(index, key, details) {
        if (key === Qt.Key_Right) {
            if (!details) nav.set("rank-detail-" + index);
            return;
        }
        if (key === Qt.Key_Left) {
            if (details) nav.set("catalog-card-" + index);
            else if (!nav.set("rank-category-" + activeRankCategory)) shell.focusSidebar();
            return;
        }
        if (key !== Qt.Key_Up && key !== Qt.Key_Down) return;
        const next = index + (key === Qt.Key_Down ? 1 : -1);
        if (next < 0) {
            if (filtersOpen && nav.set("rank-panel-0-0")) return;
            if (narrowRank && nav.set("rank-category-" + activeRankCategory)) return;
            if (!nav.set("rank-main-" + activeRankGroup)) nav.set("rank-source-0");
            return;
        }
        if (next >= resultItems.length) return;
        if (details && nav.set("rank-detail-" + next)) return;
        nav.set("catalog-card-" + next);
    }
    function chooseRankCategory(value) {
        app.load("rank", { rank_sub: String(value), rank_panel: "" });
    }
    function loadRadar(refresh) {
        if (radarLoading)
            return;
        radarLoading = true;
        radarError = "";
        app.request('/api/v1/radar', refresh ? {
            refresh: String(Date.now())
        } : {}, null, (d, e) => {
            radarLoading = false;
            radarError = e;
            if (!e)
                radarData = d;
        }, "GET", page);
    }
    function radarNumber(value) {
        if (value === null || value === undefined || !isFinite(Number(value)))
            return "—";
        const n = Number(value);
        return n >= 100000000 ? (n / 100000000).toFixed(1) + "亿" : n >= 10000 ? (n / 10000).toFixed(1) + "万" : String(n);
    }
    function radarTypeLabel(value) {
        return ({
                real: "真人",
                ai: "AI",
                comic: "漫剧"
            })[value] || "未知";
    }
    function radarRate(value) {
        return value === null || value === undefined || !isFinite(Number(value)) ? "—" : (Number(value) * 100).toFixed(2) + "%";
    }
    function radarColumnWidth(index) {
        const widths = growth ? [46, -1, 58, 92, 100, 88, 100, 118] : [46, 76, -1, 58, 92, 100, 100, 54, 54];
        return widths[index] < 0 ? Math.max(120, page.width - 28 - widths.filter(x => x >= 0).reduce((a, b) => a + b + 13, 0)) : widths[index] + 13;
    }
    function entry() {
        if (app.section === "browse")
            return "search-input";
        if (resultItems.length)
            return "catalog-card-0";
        return "catalog-retry";
    }
    function update(key, value) {
        const patch = {};
        patch[key] = value;
        app.load(app.section, patch);
    }
    UiText {
        visible: !page.ranked
        rawText: (app.sidebarItems.find(entry => entry.id === app.section) || {}).label || ""
        font.pixelSize: 48
        font.weight: Font.Bold
        color: "#f1f1f3"
    }
    CatalogHeader {
        shell: page.shell
        // A hidden TextInput and search actions still cost construction and
        // register navigation nodes. Materialize this group only on search.
        shown: app.section === "browse"
        width: parent.width
        sourceComponent: Column {
            visible: app.section === "browse"
            // Keyword actions can replace TextInput's initial binding. A cached
            // group must enter with the same committed query as a fresh group.
            onVisibleChanged: if (visible && search) {
                search.value = Qt.binding(() => page.app.query);
                search.editing = false;
            }
            width: parent.width
            spacing: 18
            Flow {
                width: parent.width
                spacing: 14
                SearchBox {
                    id: search
                    width: page.width < submit.width + scan.width + 300
                        ? page.width : page.width - submit.width - scan.width - 28
                    nav: page.nav
                    shell: page.shell
                    app: page.app
                    value: app.query
                    reveal: page.reveal
                    direction: function (key) {
                        if (key === Qt.Key_Down) {
                            nav.set(app.suggestions.length ? "suggest-0" : "search-submit");
                            return true;
                        }
                        return key === Qt.Key_Up;
                    }
                    onSubmitted: text => {
                        app.search(text);
                        Qt.callLater(() => nav.set(app.suggestions.length ? "suggest-0" : "search-submit"));
                    }
                }
                Action {
                    id: submit
                    nav: page.nav
                    shell: page.shell
                    navId: "search-submit"
                    icon: "search"
                    text: "搜索"
                    flat: true
                    reveal: page.reveal
                    onClicked: {
                        app.search(search.value);
                        Qt.inputMethod.hide();
                        Qt.callLater(() => nav.set(app.suggestions.length ? "suggest-0" : "search-submit"));
                    }
                }
                Action {
                    id: scan
                    nav: page.nav
                    shell: page.shell
                    navId: "search-scan"
                    text: "扫码输入"
                    icon: "scan"
                    flat: true
                    reveal: page.reveal
                    onClicked: shell.phoneInput.startPhone(true)
                }
            }
            Flow {
                width: parent.width
                spacing: 10
                Repeater {
                    model: app.suggestions
                    delegate: Action {
                        required property var modelData
                        required property int index
                        nav: page.nav
                        shell: page.shell
                        navId: "suggest-" + index
                        flat: true
                        text: String(modelData.name || modelData.title || "")
                        reveal: page.reveal
                        onClicked: {
                            if (modelData.kind === "short_play_actor" && modelData.actor_id)
                                shell.showActor({
                                    id: modelData.actor_id,
                                    name: modelData.name
                                });
                            else if (modelData.drama)
                                shell.openDetails(modelData.drama);
                            else {
                                search.value = text;
                                app.search(text);
                            }
                        }
                    }
                }
            }
            ChoiceRow {
                visible: app.searchHistory.length > 0 && app.query === ""
                nav: page.nav
                shell: page.shell
                navPrefix: "history-keyword"
                label: "最近搜索"
                options: app.searchHistory.map(x => ({
                            id: x,
                            label: x
                        }))
                reveal: page.reveal
                onChosen: value => {
                    search.value = value;
                    app.search(value);
                }
            }
            ChoiceRow {
                visible: (app.discovery.guesses || []).length > 0 && app.query === ""
                nav: page.nav
                shell: page.shell
                navPrefix: "guess"
                label: "猜你想搜"
                options: (app.discovery.guesses || []).map(x => ({
                            id: x.query || x.title,
                            label: x.title
                        }))
                reveal: page.reveal
                onChosen: value => {
                    search.value = value;
                    app.search(value);
                }
            }
            Column {
                visible: app.query === "" && page.searchBoards.length > 0
                width: parent.width
                spacing: 14
                Row {
                    spacing: 24
                    UiText {
                        rawText: "热门搜索"
                        font.pixelSize: 21
                        font.weight: Font.DemiBold
                        color: "#f1f1f3"
                        anchors.verticalCenter: parent.verticalCenter
                    }
                    Repeater {
                        model: page.searchBoards
                        delegate: Action {
                            required property var modelData
                            required property int index
                            nav: page.nav
                            shell: page.shell
                            navId: "hot-board-" + index
                            flat: true
                            height: 56
                            text: modelData.id === "comic" ? "漫剧热搜" : "短剧热搜"
                            selected: modelData === page.selectedBoard
                            reveal: page.reveal
                            onClicked: page.hotBoard = modelData.id
                        }
                    }
                }
                Flow {
                    width: parent.width
                    spacing: 14
                    Repeater {
                        model: (page.selectedBoard.items || []).slice(0, 6)
                        delegate: Action {
                            required property var modelData
                            required property int index
                            nav: page.nav
                            shell: page.shell
                            navId: "hot-search-" + index
                            flat: true
                            width: (page.width - 28) / 3
                            height: 58
                            accessibleLabel: String(modelData.title || modelData.query || "")
                            text: ""
                            reveal: page.reveal
                            onClicked: {
                                if (modelData.series_id)
                                    shell.enterPlayback(modelData, null, false);
                                else {
                                    search.value = modelData.query || modelData.title;
                                    app.search(search.value);
                                }
                            }
                            UiText {
                                x: 24
                                anchors.verticalCenter: parent.verticalCenter
                                rawText: String(modelData.position || index + 1)
                                font.pixelSize: 22
                                color: parent.foreground
                            }
                            UiText {
                                x: 62
                                width: parent.width - 130
                                anchors.verticalCenter: parent.verticalCenter
                                rawText: modelData.title || ""
                                font.pixelSize: 22
                                color: parent.foreground
                                elide: Text.ElideRight
                            }
                        }
                    }
                }
            }
            Row {
                visible: app.query !== ""
                spacing: 18
                UiText {
                    rawText: "搜索：" + app.query
                    color: "#b8b8bf"
                    font.pixelSize: 20
                    anchors.verticalCenter: parent.verticalCenter
                }
                Action {
                    nav: page.nav
                    shell: page.shell
                    navId: "clear-search"
                    flat: true
                    text: "清除搜索"
                    reveal: page.reveal
                    onClicked: {
                        app.query = "";
                        search.value = "";
                        app.suggestions = [];
                        app.load("browse");
                    }
                }
            }
            Row {
                visible: app.query === ""
                width: parent.width
                UiText {
                    rawText: "筛选：全部短剧"
                    color: "#b8b8bf"
                    font.pixelSize: 16
                    width: parent.width - 200
                    anchors.verticalCenter: parent.verticalCenter
                }
                Action {
                    nav: page.nav
                    shell: page.shell
                    navId: "browse-filter"
                    flat: true
                    text: page.filtersOpen ? "收起筛选" : "展开筛选"
                    reveal: page.reveal
                    onClicked: page.filtersOpen = !page.filtersOpen
                }
            }
            Column {
                visible: page.filtersOpen && app.query === ""
                width: parent.width
                spacing: 8
                Repeater {
                    model: page.shownBrowseSchema.filters || []
                    delegate: ChoiceRow {
                        required property var modelData
                        required property int index
                        nav: page.nav
                        shell: page.shell
                        navPrefix: "filter-" + index
                        label: modelData.label || ""
                        options: modelData.options || []
                        value: String(app.filters[modelData.type || modelData.key] || ((options[0] || {}).id) || "")
                        reveal: page.reveal
                        onChosen: value => page.update(modelData.type || modelData.key, value)
                    }
                }
            }
        }
    }
    CatalogHeader {
        shell: page.shell
        shown: app.section === "latest"
        width: parent.width
        sourceComponent: Column {
            visible: app.section === "latest"
            width: parent.width
            spacing: 8
            ChoiceRow {
                nav: page.nav
                shell: page.shell
                navPrefix: "new-view"
                options: [
                    {
                        id: "new",
                        label: "新剧"
                    },
                    {
                        id: "calendar",
                        label: "追剧日历"
                    }
                ]
                value: app.filters.view || "new"
                reveal: page.reveal
                onChosen: value => page.update("view", value)
            }
            ChoiceRow {
                visible: app.filters.view !== "calendar"
                nav: page.nav
                shell: page.shell
                navPrefix: "new-gender"
                options: [
                    {
                        id: "",
                        label: "全部"
                    },
                    {
                        id: "1",
                        label: "男频"
                    },
                    {
                        id: "0",
                        label: "女频"
                    }
                ]
                value: app.filters.gender || ""
                reveal: page.reveal
                onChosen: value => page.update("gender", value)
            }
            ChoiceRow {
                visible: app.filters.view === "calendar"
                nav: page.nav
                shell: page.shell
                navPrefix: "calendar-date"
                options: ((page.shownCalendarSchema.calendar || {}).dates || page.shownCalendarSchema.dates || []).map(d => typeof d === "object" ? d : ({
                            id: String(d),
                            label: String(d).slice(4, 6) + "/" + String(d).slice(6, 8)
                        }))
                value: app.filters.date || (page.shownCalendarSchema.calendar || {}).current_date || ""
                reveal: page.reveal
                onChosen: value => page.update("date", value)
            }
        }
    }
    CatalogHeader {
        shell: page.shell
        shown: app.section === "favorites" || app.section === "history"
        width: parent.width
        sourceComponent: Item {
            width: page.width
            height: 72
            visible: app.section === "favorites" || app.section === "history"
            ChoiceRow {
                visible: app.section === "favorites"
                anchors.left: parent.left
                anchors.verticalCenter: parent.verticalCenter
                width: Math.max(0, Math.min(480, manageLibraryButton.x - 20))
                nav: page.nav
                shell: page.shell
                navPrefix: "library-view"
                options: [
                    {
                        id: "favorites",
                        label: "收藏"
                    },
                    {
                        id: "likes",
                        label: "点赞"
                    }
                ]
                value: app.filters.view || "favorites"
                reveal: page.reveal
                onChosen: value => page.update("view", value)
            }
            UiText {
                visible: app.section === "history"
                anchors.left: parent.left
                width: Math.max(0, manageLibraryButton.x - 20)
                anchors.verticalCenter: parent.verticalCenter
                rawText: "按最近观看排序"
                color: "#b8b8bf"
                font.pixelSize: 16
            }
            Action {
                id: manageLibraryButton
                anchors.right: parent.right
                anchors.rightMargin: 8
                anchors.verticalCenter: parent.verticalCenter
                height: 56
                enabled: !app.loading && app.items.length > 0
                nav: page.nav
                shell: page.shell
                navId: "library-manage"
                flat: true
                text: "管理"
                reveal: page.reveal
                direction: function (key) {
                    if (key === Qt.Key_Down) return !!nav.set("catalog-card-0");
                    if (key === Qt.Key_Left && app.section === "favorites")
                        return !!nav.set("library-view-" + (app.filters.view === "likes" ? 1 : 0));
                    return false;
                }
                onClicked: shell.manageLibrary()
            }
        }
    }
    CatalogHeader {
        shell: page.shell
        shown: app.section === "follows"
        width: parent.width
        sourceComponent: Row {
            visible: app.section === "follows"
            spacing: 18
            ChoiceRow {
                width: 600
                nav: page.nav
                shell: page.shell
                navPrefix: "follow-view"
                options: [
                    {
                        id: "updates",
                        label: "追更"
                    },
                    {
                        id: "reservations",
                        label: "预约"
                    }
                ]
                value: app.filters.view || "updates"
                reveal: page.reveal
                onChosen: value => page.update("view", value)
            }
            Action {
                nav: page.nav
                shell: page.shell
                navId: "notifications"
                flat: true
                text: "通知"
                icon: "bell"
                reveal: page.reveal
                onClicked: shell.openNotifications()
            }
        }
    }
    CatalogHeader {
        shell: page.shell
        shown: app.section === "follows" && app.filters.view === "reservations"
        width: parent.width
        sourceComponent: ChoiceRow {
            visible: app.section === "follows" && app.filters.view === "reservations"
            nav: page.nav
            shell: page.shell
            navPrefix: "reservation-mode"
            options: [
                {
                    id: "upcoming",
                    label: "待上线"
                },
                {
                    id: "online",
                    label: "已上线"
                }
            ]
            value: app.filters.mode || "upcoming"
            reveal: page.reveal
            onChosen: value => page.update("mode", value)
        }
    }
    CatalogHeader {
        id: rankHeader
        shell: page.shell
        shown: page.ranked
        x: page.rankInset
        width: page.rankHeaderWidth
        z: 100
        sourceComponent: Item {
            visible: page.ranked
            width: parent.width
            height: rankHeaderColumn.height + 8
            z: 100
            Rectangle {
                x: 0
                y: page.renderedOffset - page.topPadding
                width: parent.width
                height: rankHeader.height + page.topPadding + Math.max(0, page.spacing - page.rankFocusClearance)
                color: "#0a0a0a"
            }
            // The pinned rail belongs above the header backdrop, not the results layer.
            Item {
                visible: results.visible && page.officialRank && !page.narrowRank
                width: page.rankLayout.categoryWidth
                height: page.height
                y: page.renderedOffset + rankHeader.height + 20
                z: 101
                Rectangle {
                    anchors.fill: parent
                    color: "#0a0a0a"
                }
                Column {
                    spacing: 8
                    Repeater {
                        model: page.selectedRanks.children || []
                        delegate: Action {
                            required property var modelData
                            required property int index
                            nav: page.nav
                            shell: page.shell
                            navId: "rank-category-" + index
                            navOrder: index
                            flat: true
                            choice: true
                            width: page.rankLayout.categoryWidth
                            height: 54
                            text: modelData.label || ""
                            selected: String(modelData.id) === String(page.subRank.id)
                            z: focused ? 1 : 0
                            onClicked: page.chooseRankCategory(modelData.id)
                            direction: function (key) {
                                if (key === Qt.Key_Right) {
                                    if (!page.filtersOpen || !nav.set("rank-panel-0-0"))
                                        nav.set("catalog-card-0");
                                    return true;
                                }
                                if (key === Qt.Key_Up) {
                                    nav.set(index > 0 ? "rank-category-" + (index - 1) : "rank-source-0");
                                    return true;
                                }
                                if (key === Qt.Key_Down) {
                                    nav.set("rank-category-" + Math.min((page.selectedRanks.children || []).length - 1, index + 1));
                                    return true;
                                }
                                return false;
                            }
                        }
                    }
                }
            }
            Column {
                id: rankHeaderColumn
                y: page.renderedOffset
                width: parent.width
                spacing: page.officialRank ? page.rankGap : 28
                Row {
                    width: parent.width
                    spacing: page.officialRank ? page.rankGap : 28
                    UiText {
                        id: rankPageTitle
                        rawText: "排行榜"
                        font.pixelSize: page.shortRank ? 32 : page.narrowRank ? 37 : 48
                        font.weight: Font.Bold
                        color: "#f1f1f3"
                        anchors.verticalCenter: parent.verticalCenter
                    }
                    ChoiceRow {
                        width: Math.max(0, parent.width - rankPageTitle.width
                            - (page.radar ? 0 : rankFilterButton.width + parent.spacing) - parent.spacing)
                        nav: page.nav
                        shell: page.shell
                        navPrefix: "rank-source"
                        optionHeight: page.shortRank ? 40 : 56
                        options: [
                            {
                                id: "official",
                                label: "红果榜"
                            },
                            {
                                id: "radar",
                                label: "榜单雷达"
                            }
                        ]
                        value: page.radar ? "radar" : "official"
                        reveal: function () {}
                        onChosen: value => {
                            page.radar = value === "radar";
                            if (page.radar && !Object.keys(page.radarData).length)
                                page.loadRadar(false);
                        }
                    }
                    Action {
                        id: rankFilterButton
                        visible: !page.radar
                        nav: page.nav
                        shell: page.shell
                        navId: "rank-filter"
                        height: page.shortRank ? 42 : 60
                        anchors.verticalCenter: parent.verticalCenter
                        flat: true
                        text: page.filtersOpen ? "收起筛选" : "筛选"
                        enabled: (page.subRank.panels || []).length > 0
                        reveal: function () {}
                        onClicked: {
                            page.filtersOpen = !page.filtersOpen;
                            if (page.filtersOpen)
                                Qt.callLater(() => nav.set("rank-panel-0-0"));
                        }
                    }
                }
                ChoiceRow {
                    visible: !page.radar
                    nav: page.nav
                    shell: page.shell
                    navPrefix: "rank-main"
                    x: page.rankRail
                    width: page.rankCardWidth
                    optionHeight: page.shortRank ? 40 : 56
                    centered: true
                    options: page.shownRankSchema.ranks || []
                    value: String(page.selectedRanks.id || "")
                    reveal: function () {}
                    onChosen: value => app.load("rank", {
                            rank: value,
                            rank_sub: "",
                            rank_panel: ""
                        })
                }
            }
        }
    }
    CatalogHeader {
        shell: page.shell
        shown: page.ranked
        x: page.rankInset
        width: page.rankHeaderWidth
        sourceComponent: Column {
            visible: page.ranked
            width: parent.width
            spacing: page.officialRank ? page.rankGap : 28
            ChoiceRow {
                visible: page.officialRank && page.narrowRank && options.length > 0
                width: parent.width
                nav: page.nav
                shell: page.shell
                navPrefix: "rank-category"
                optionHeight: page.shortRank ? 42 : 56
                options: page.selectedRanks.children || []
                value: String(page.subRank.id || "")
                reveal: page.reveal
                keyHandler: function(key) {
                    if (key === Qt.Key_Down)
                        return page.filtersOpen && nav.set("rank-panel-0-0") || nav.set("catalog-card-0");
                    if (key === Qt.Key_Up) return nav.set("rank-main-" + page.activeRankGroup);
                    return false;
                }
                onChosen: value => page.chooseRankCategory(value)
            }
            Row {
                visible: !page.radar
                width: page.rankCardWidth
                x: page.rankRail
                UiText {
                    rawText: page.subRank.label || page.selectedRanks.label || "排行榜"
                    font.pixelSize: 21
                    font.weight: Font.DemiBold
                    color: "#f1f1f3"
                    width: Math.max(60, parent.width - rankCount.implicitWidth)
                    elide: Text.ElideRight
                }
                UiText {
                    id: rankCount
                    rawText: "已加载 " + app.items.length + " 部"
                    font.pixelSize: 16
                    color: "#b8b8bf"
                }
            }
            Column {
                visible: page.filtersOpen && !page.radar
                width: page.rankCardWidth
                x: page.rankRail
                Repeater {
                    model: page.subRank.panels || []
                    delegate: ChoiceRow {
                        required property var modelData
                        required property int index
                        nav: page.nav
                        shell: page.shell
                        navPrefix: "rank-panel-" + index
                        label: modelData.label || ""
                        options: modelData.options || []
                        value: String(app.filters[modelData.type || "rank_panel"] || "")
                        reveal: page.reveal
                        onChosen: value => page.update(modelData.type || "rank_panel", value)
                    }
                }
            }
            Row {
                visible: page.radar
                width: parent.width
                UiText {
                    rawText: "榜单雷达"
                    font.pixelSize: 21
                    font.weight: Font.DemiBold
                    color: "#f1f1f3"
                    width: parent.width - radarRefresh.width
                    anchors.verticalCenter: parent.verticalCenter
                }
                Action {
                    id: radarRefresh
                    nav: page.nav
                    shell: page.shell
                    navId: "radar-refresh"
                    text: "刷新"
                    flat: true
                    busy: page.radarLoading
                    reveal: page.reveal
                    onClicked: page.loadRadar(true)
                }
            }
            UiText {
                visible: page.radar
                width: parent.width
                font.pixelSize: 16
                color: "#b8b8bf"
                rawText: page.radarError || ("官方榜 " + (((page.radarData.ranks || {})[page.radarKind] || {}).date || ((page.radarData.ranks || {})[page.radarKind] || {}).rank_date || "—") + " · 飙升榜 " + ((page.radarData.growth || {}).date || "—") + (page.radarData.ranks_stale || page.radarData.growth_stale ? " · 使用最近成功数据" : ""))
            }
            ChoiceRow {
                visible: page.radar
                nav: page.nav
                shell: page.shell
                navPrefix: "radar-view"
                options: [
                    {
                        id: "rank",
                        label: "官方榜"
                    },
                    {
                        id: "growth",
                        label: "飙升榜"
                    }
                ]
                value: page.growth ? "growth" : "rank"
                reveal: page.reveal
                onChosen: value => page.growth = value === "growth"
            }
            ChoiceRow {
                visible: page.radar
                nav: page.nav
                shell: page.shell
                navPrefix: "radar-kind"
                options: page.growth ? [
                    {
                        id: "d_hot",
                        label: "热度日增"
                    },
                    {
                        id: "d_fav",
                        label: "收藏日增"
                    },
                    {
                        id: "r_hot",
                        label: "热度增长率"
                    }
                ] : [
                    {
                        id: "hot",
                        label: "综合"
                    },
                    {
                        id: "real",
                        label: "真人"
                    },
                    {
                        id: "ai",
                        label: "AI"
                    },
                    {
                        id: "comic",
                        label: "漫剧"
                    }
                ]
                value: page.growth ? page.growthMetric : page.radarKind
                reveal: page.reveal
                onChosen: value => {
                    if (page.growth)
                        page.growthMetric = value;
                    else
                        page.radarKind = value;
                }
            }
            ChoiceRow {
                visible: page.radar && page.growth
                nav: page.nav
                shell: page.shell
                navPrefix: "radar-type"
                options: [
                    {
                        id: "all",
                        label: "全部"
                    },
                    {
                        id: "real",
                        label: "真人"
                    },
                    {
                        id: "ai",
                        label: "AI"
                    },
                    {
                        id: "comic",
                        label: "漫剧"
                    },
                    {
                        id: "unknown",
                        label: "未知"
                    }
                ]
                value: page.radarType
                reveal: page.reveal
                onChosen: value => page.radarType = value
            }
            Row {
                visible: page.radar
                spacing: 0
                Repeater {
                    model: page.growth ? ["名次", "剧名", "类型", "热度", "热度日增", "增长率", "收藏日增", "7日热度增量"] : ["名次", "变化", "剧名", "类型", "热度", "热度日增", "收藏日增", "评分", "在榜"]
                    delegate: UiText {
                        required property string modelData
                        required property int index
                        rawText: modelData
                        width: page.radarColumnWidth(index)
                        font.pixelSize: 13
                        color: "#b8b8bf"
                    }
                }
            }
        }
    }
    Item {
        id: results
        // Favorites can shrink a reused grid. Finish replacing/removing
        // its slots before revealing their layers; no extra frame is delayed.
        visible: !page.holdingGrid && (!page.committingGrid
            || app.section !== "favorites") && (!page.officialRank || (!app.loading && !app.error))
        enabled: !page.holdingGrid && !page.committingGrid
        width: page.width
        height: page.ranked || page.publication ? page.resultItems.length * page.rowStride : Math.ceil(page.resultItems.length / page.columns) * (page.cardWidth * 1.5 + 124)
        Repeater {
            id: resultSlots
            model: resultKeys
            delegate: Loader {
                id: slot
                // Keep logical slots cheap; only row controls near the viewport
                // are instantiated. The active focus and morph source stay pinned.
                active: page.holdingGrid || page.committingGrid ? counted : !shell.virtualCatalog || (!page.rowLayout && !shell.virtualCatalogGrid)
                    || index === 0 || index === page.focusedCardIndex || index === page.requestedIndex
                    || (y + height > page.residentTop && y < page.residentBottom)
                    || index === page.morphIndex
                property bool counted: false
                onStatusChanged: {
                    const ready = status === Loader.Ready;
                    if (ready && !counted) shell.catalogCreates++;
                    if (ready !== counted) {
                        if (!ready) shell.catalogRemoves++;
                        page.residentCount += ready ? 1 : -1;
                        counted = ready;
                    }
                }
                Component.onDestruction: if (counted) { page.residentCount--; shell.catalogRemoves++; }
                // Keep visible/focus/morph targets synchronous. Incubate only
                // the extra grid row outside the live viewport, so prefetch
                // construction does not join the route's first visible frame.
                asynchronous: shell.asynchronousCatalog || shell.incubateOverscan && page.gridVirtualized
                    && index !== 0 && index !== page.focusedCardIndex && index !== page.requestedIndex
                    && index !== page.morphIndex
                    && (y + height <= page.visibleGridTop || y >= page.visibleGridBottom)
                required property string seriesKey
                readonly property var modelData: page.resultItems[index] || {}
                required property int index
                x: page.officialRank ? page.rankInset + page.rankRail : page.rowLayout ? 0 : (index % page.columns) * (page.cardWidth + 26)
                y: page.rowLayout ? index * page.rowStride : Math.floor(index / page.columns) * (page.cardWidth * 1.5 + 124)
                width: page.officialRank ? page.rankCardWidth : page.rowLayout ? page.width : page.cardWidth
                height: page.officialRank ? page.rankCardHeight : page.radar ? 58 : page.publication ? 160 : page.cardWidth * 1.5 + 98
                sourceComponent: page.radar ? radarComponent : page.officialRank ? rankComponent : page.publication ? rowComponent : posterComponent
                Component {
                    id: rankComponent
                    RankCard {
                        id: rankCard
                        app: page.app
                        shell: page.shell
                        nav: page.nav
                        item: slot.modelData
                        index: slot.index
                        board: page.subRank.label || ""
                        reveal: page.reveal
                        renderingEnabled: true
                        onNavigate: (key, details) => page.rankResultKey(slot.index, key, details)
                        onRowFocused: {
                            page.focusedCardIndex = slot.index;
                            if (slot.index >= page.resultItems.length - 8) app.more();
                        }
                        onPlayRequested: _ => shell.enterPlayback(slot.modelData, rankCard, false)
                        onDetailRequested: shell.openDetails(slot.modelData)
                        onActorRequested: shell.showActor({ id: slot.modelData.actor_id, name: slot.modelData.title })
                        onReservationRequested: shell.reserve(slot.modelData)
                    }
                }
                Component {
                    id: radarComponent
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "catalog-card-" + slot.index
                        navOrder: 100 + slot.index
                        direction: function (key) {
                            if (key !== Qt.Key_Up && key !== Qt.Key_Down) return false;
                            const next = slot.index + (key === Qt.Key_Down ? 1 : -1);
                            if (next < 0) return false;
                            if (next < page.resultItems.length) nav.set("catalog-card-" + next);
                            return true;
                        }
                        flat: true
                        width: slot.width
                        height: 58
                        accessibleLabel: String(slot.modelData.title || "")
                        text: ""
                        reveal: page.reveal
                        onClicked: shell.enterPlayback(Object.assign({}, slot.modelData, {
                            series_id: String(slot.modelData.id || slot.modelData.series_id)
                        }), null, false)
                        Row {
                            anchors.verticalCenter: parent.verticalCenter
                            x: 14
                            spacing: 0
                            Repeater {
                                model: page.growth ? [String(slot.index + 1), slot.modelData.title || "", page.radarTypeLabel(page.growth || page.radarKind === "hot" ? slot.modelData.type : page.radarKind), page.radarNumber(slot.modelData.hot), page.radarNumber(slot.modelData.d_hot), page.radarRate(slot.modelData.r_hot), page.radarNumber(slot.modelData.d_fav), page.radarNumber(slot.modelData.d7_hot)] : [String(slot.index + 1), slot.modelData.delta > 0 ? "↑ " + slot.modelData.delta : slot.modelData.delta < 0 ? "↓ " + Math.abs(slot.modelData.delta) : "— 持平", slot.modelData.title || "", page.radarTypeLabel(page.growth || page.radarKind === "hot" ? slot.modelData.type : page.radarKind), page.radarNumber(slot.modelData.hot), page.radarNumber(slot.modelData.d_hot), page.radarNumber(slot.modelData.d_fav), String(slot.modelData.score || "—"), String(slot.modelData.streak || "—")]
                                delegate: UiText {
                                    required property string modelData
                                    required property int index
                                    rawText: modelData
                                    width: page.radarColumnWidth(index)
                                    font.pixelSize: 15
                                    elide: Text.ElideRight
                                    color: parent.parent.foreground
                                }
                            }
                        }
                    }
                }
                Component {
                    id: posterComponent
                    Poster {
                        renderingEnabled: !shell.cullCards || focused || (slot.y + slot.height >= page.residentTop && slot.y <= page.residentBottom)
                        item: slot.modelData
                        subtitle: app.section === "latest" ? ((slot.modelData.tags || []).slice(0, 3).join(" · ") || "新剧") : app.section === "follows" && slot.modelData.latest_watched_episode ? "已看第" + slot.modelData.latest_watched_episode + "集" : ""
                        status: app.section === "latest" ? (slot.modelData.score ? slot.modelData.score + " 分" : "共" + (slot.modelData.episode_count || 0) + "集") : app.section === "follows" ? (String(slot.modelData.series_status) === "1" ? "已完结" : slot.modelData.has_watched_latest_episode ? "已追平" : slot.modelData.show_update_frequency || "更新中") : ""
                        nav: page.nav
                        shell: page.shell
                        navId: "catalog-card-" + slot.index
                        navOrder: 100 + slot.index
                        lightTarget: slot.index < page.focusedCardIndex ? .9 : slot.index > page.focusedCardIndex ? .1 : .5
                        width: slot.width
                        reveal: page.reveal
                        navEnabled: !shell.opened
                        direction: function (key) {
                            const column = slot.index % page.columns;
                            let next = slot.index;
                            if (key === Qt.Key_Left) {
                                if (!column) return false;
                                next--;
                            } else if (key === Qt.Key_Right) {
                                if (column === page.columns - 1 || next + 1 >= page.resultItems.length) return true;
                                next++;
                            } else if (key === Qt.Key_Up) {
                                if (next < page.columns) return false;
                                next -= page.columns;
                            } else if (key === Qt.Key_Down) {
                                if (Math.floor(next / page.columns) === Math.floor((page.resultItems.length - 1) / page.columns)) return true;
                                next = Math.min(page.resultItems.length - 1, next + page.columns);
                            } else return false;
                            nav.set("catalog-card-" + next);
                            return true;
                        }
                        onFocusedByRemote: {
                            page.focusedCardIndex = slot.index;
                            if (slot.index > app.items.length - 18)
                                app.more();
                        }
                        onClicked: shell.enterPlayback(item, this, false)
                    }
                }
                Component {
                    id: rowComponent
                    Action {
                        id: publicationAction
                        nav: page.nav
                        shell: page.shell
                        navId: "catalog-card-" + slot.index
                        navOrder: 100 + slot.index
                        width: slot.width
                        height: 160
                        radius: 13
                        flat: true
                        cardRole: true
                        reveal: page.reveal
                        accessibleLabel: String(slot.modelData.title || "")
                        text: ""
                        onFocusedByRemote: {
                            page.focusedCardIndex = slot.index;
                            if (slot.index > app.items.length - 8) app.more();
                        }
                        onClicked: {
                            page.focusedCardIndex = slot.index;
                            if (slot.modelData.actor_id)
                                shell.showActor({
                                    id: slot.modelData.actor_id,
                                    name: slot.modelData.title
                                });
                            else if (slot.modelData.upcoming)
                                shell.reserve(slot.modelData);
                            else
                                shell.enterPlayback(slot.modelData, poster, false);
                        }
                        direction: function (key) {
                            if (key === Qt.Key_Right) {
                                nav.set("rank-play-" + slot.index);
                                return true;
                            }
                            if (key === Qt.Key_Up) {
                                if (slot.index > 0)
                                    nav.set("catalog-card-" + (slot.index - 1));
                                else if (page.filtersOpen && !page.radar) {
                                    if (!nav.set("rank-panel-0-0"))
                                        nav.set("rank-filter");
                                } else
                                    nav.set(page.radar ? "radar-kind-0" : "rank-source-0");
                                return true;
                            }
                            if (key === Qt.Key_Down) {
                                if (slot.index + 1 < page.resultItems.length)
                                    nav.set("catalog-card-" + (slot.index + 1));
                                return true;
                            }
                            return false;
                        }
                        Image {
                            id: poster
                            x: 16
                            y: 16
                            width: 86
                            height: 120
                            source: !shell.cullCards || parent.focused || shell.sourceFace === poster || (slot.y + slot.height >= page.residentTop && slot.y <= page.residentBottom) ? app.cover(slot.modelData) : ""
                            sourceSize.width: 240
                            fillMode: Image.PreserveAspectCrop
                            property var face: poster
                            opacity: shell.sourceCoverOpacity(poster)
                        }
                        Column {
                            x: poster.x + poster.width + 24
                            y: 26
                            width: parent.width - x - 170
                            spacing: 7
                            UiText {
                                width: parent.width
                                rawText: slot.modelData.title || ""
                                font.pixelSize: 21
                                font.weight: Font.DemiBold
                                color: publicationAction.foreground
                                elide: Text.ElideRight
                            }
                            UiText {
                                rawText: "全" + (slot.modelData.episode_count || 0) + "集"
                                font.pixelSize: 15
                                color: publicationAction.secondaryInk
                            }
                            UiText {
                                width: parent.width
                                rawText: slot.modelData.intro || "暂无简介"
                                maximumLineCount: 2
                                wrapMode: Text.Wrap
                                elide: Text.ElideRight
                                font.pixelSize: 15
                                color: publicationAction.secondaryInk
                            }
                        }
                        Column {
                            anchors.right: parent.right
                            anchors.rightMargin: 24
                            y: 48
                            spacing: 13
                            Action {
                                nav: page.nav
                                shell: page.shell
                                navId: "rank-play-" + slot.index
                                direction: function (key) {
                                    if (key !== Qt.Key_Left) return false;
                                    nav.set("catalog-card-" + slot.index);
                                    return true;
                                }
                                width: 130
                                height: 48
                                flat: true
                                fontSize: 18
                                text: slot.modelData.actor_id ? "作品" : slot.modelData.upcoming ? (slot.modelData.reserved ? "取消预约" : "预约") : "播放"
                                reveal: page.reveal
                                enabled: !slot.modelData.upcoming || !!slot.modelData.reservation_id
                                onClicked: {
                                    if (slot.modelData.actor_id)
                                        shell.showActor({
                                            id: slot.modelData.actor_id,
                                            name: slot.modelData.title
                                        });
                                    else if (slot.modelData.upcoming)
                                        shell.reserve(slot.modelData);
                                    else {
                                        page.focusedCardIndex = slot.index;
                                        shell.enterPlayback(slot.modelData, poster, false);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    Column {
        visible: app.loading || app.error !== "" || (!app.loading && page.resultItems.length === 0)
        x: page.officialRank ? page.rankInset + page.rankRail : 0
        width: page.officialRank ? page.rankCardWidth : parent.width
        spacing: 18
        UiText {
            width: parent.width
            wrapMode: Text.Wrap
            rawText: app.loading ? (page.officialRank ? "正在加载榜单…" : "正在加载…")
                : page.officialRank ? (app.error ? "暂时无法加载榜单，请重试。" : "这个榜单暂无短剧。可以切换分类或重新加载。")
                : app.error || ((app.section === "history") ? "还没有观看记录" : app.section === "favorites" ? "还没有收藏短剧" : app.section === "follows" ? "还没有追更短剧" : "没有找到相关短剧")
            font.pixelSize: 24
            color: "#b8b8bf"
        }
        Action {
            visible: app.loading
            nav: page.nav
            shell: page.shell
            navId: "catalog-loading"
            flat: true
            text: "正在加载…"
            busy: true
            reveal: page.reveal
        }
        Action {
            visible: !app.loading
            nav: page.nav
            shell: page.shell
            navId: "catalog-retry"
            text: page.officialRank ? (app.error ? "重试榜单" : "重新加载") : app.error ? "重试" : "去发现短剧"
            flat: true
            reveal: page.reveal
            onClicked: {
                if (app.error || page.officialRank)
                    app.load(app.section, null, true);
                else
                    shell.activateSection("home", true);
            }
        }
    }
    UiText {
        visible: app.moreLoading
        x: page.officialRank ? page.rankInset + page.rankRail : 0
        rawText: "正在加载更多…"
        font.pixelSize: 18
        color: "#b8b8bf"
    }
}
