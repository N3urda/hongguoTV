import QtQuick
import ".."

Item {
    id: homePage
    property var shell
    property var app
    property var nav
    property var pageItems: []
    property int delegatesCreated: 0
    property int delegatesRemoved: 0
    // A JS-array model resets Repeater on every page append. Keep primitive
    // identities here so existing Poster objects (and morph anchors) survive.
    ListModel { id: cardKeys }
    function syncCards(appendFrom) {
        if (app.section !== "home") return;
        pageItems = app.items;
        shell.performanceMark("cards-sync-begin");
        const items = homePage.pageItems;
        let prefix = appendFrom === cardKeys.count ? appendFrom : 0;
        while (prefix < cardKeys.count && prefix < items.length
               && cardKeys.get(prefix).seriesKey === String(items[prefix].series_id))
            ++prefix;
        if (prefix < cardKeys.count)
            cardKeys.remove(prefix, cardKeys.count - prefix);
        for (let i = prefix; i < items.length; ++i)
            cardKeys.append({seriesKey: String(items[i].series_id)});
        shell.performanceMark("cards-sync-end");
    }
    Component.onCompleted: syncCards()
    Connections {
        target: homePage.app
        function onPageCommitted(appendFrom) { homePage.syncCards(appendFrom); }
        function onSectionChanged() { if (app.section !== "home") preview.stop(); }
    }
    property int selectedIndex: 0
    property real scroll: Math.max(0, selectedIndex - Math.max(0, Math.floor((shell.designWidth - shell.contentLeft - 100) / 188) - 1)) * 188
    // Keep two cards beyond each edge ready. Integer boundaries avoid invalidating
    // every delegate on each spring tick; the focused/morphing card stays resident.
    readonly property int firstResident: Math.max(0, Math.floor((scrollMotion.value - 25) / 188) - 2)
    readonly property int lastResident: Math.ceil((scrollMotion.value + posterViewport.width - 25) / 188) + 2
    // Fill the current/projected viewport plus two cards without relying
    // on a remote-focus event. Each response can be smaller than one screen.
    readonly property int fillTarget: Math.ceil((Math.max(scroll, scrollMotion.value) + posterViewport.width - 25) / 188) + 2
    readonly property bool needsCards: shell.active && shell.homePreviewScene && app.section === "home"
        && pageItems.length < fillTarget && app.hasMore
        && !app.loading && !app.moreLoading && !app.batchBusy && !app.error
    Timer {
        interval: 55
        running: homePage.needsCards
        onTriggered: if (homePage.needsCards) app.more()
    }
    property var selected: homePage.pageItems[selectedIndex] || {}
    property string selectedId: selected.series_id || ""
    function focusedScroll() { return Math.max(0, selectedIndex - Math.max(0, Math.floor((shell.designWidth - shell.contentLeft - 100) / 188) - 1)) * 188; }
    function entry() {
        return "home-card-" + Math.min(selectedIndex, Math.max(0, homePage.pageItems.length - 1));
    }
    function focusCard(index) {
        shell.performanceMark("card-focus-" + index);
        selectedIndex = index;
        scroll = Qt.binding(focusedScroll);
        shell.focusDirection = index > shell.previousCardIndex ? 1 : -1;
        shell.previousCardIndex = index;
        preview.restart();
    }
    onSelectedIdChanged: {
        if (!shell.opened && app.section === "home") {
            app.retargetPreview(selected);
            preview.restart();
        }
    }
    // Only one speculative source; first frame means the active decoder is warm.
    readonly property var warmCandidate: pageItems[selectedIndex + (shell.focusDirection < 0 ? -1 : 1)]
        || pageItems[selectedIndex + (shell.focusDirection < 0 ? 1 : -1)] || null
    readonly property bool mayWarmPreview: shell.active && shell.homePreviewScene && shell.playbackRequested
        && selectedId !== "" && shell.decodedPreviewId === selectedId
        && !app.mediaLoading && app.pref("recommendDirection", "all") === "all"
    onWarmCandidateChanged: if (mayWarmPreview) warmTimer.restart()
    onMayWarmPreviewChanged: if (mayWarmPreview) warmTimer.restart()
    Timer {
        id: warmTimer
        interval: 100
        onTriggered: if (homePage.mayWarmPreview) app.warmPreview(homePage.warmCandidate)
    }
    Timer {
        id: preview
        interval: app.hasWarmPreview(homePage.selected) ? 45 : 90
        onTriggered: {
            if (!homePage.selected.series_id || homePage.shell.opened || app.section !== "home")
                return;
            if (homePage.shell.progress > .001 || homePage.shell.previewHandoffBusy) {
                // Resolve this card's address during the visual handoff while
                // the old decoded picture is still needed by the compositor.
                if (homePage.shell.progress <= .001 && homePage.shell.playbackRequested)
                    app.warmPreview(homePage.selected);
                restart();
                return;
            }
            homePage.shell.preview(homePage.selected);
        }
    }
    SpringValue {
        id: scrollMotion
        target: homePage.scroll
        response: .38
        damping: 1
        animations: shell.animations
    }
    UiText {
        x: shell.contentLeft
        y: homePage.actionsY + 82
        visible: shell.previewHandoffWaiting
        rawText: "正在加载预览…"
        color: "#b8b8bf"
        font.pixelSize: 18
    }
    property real actionsY: titleColumn.y + titleColumn.height + 30
    Column {
        id: titleColumn
        x: shell.contentLeft
        y: (shell.compact ? 220 : 178) + 160 * shell.navigationProgress
        spacing: 18
        width: shell.compact ? shell.designWidth - shell.contentLeft - 84 : 720
        opacity: 1 - shell.navigationProgress
        UiText {
            rawText: "第" + app.episode + "集 · 全" + (homePage.selected.episode_count || 0) + "集"
            font.pixelSize: 16
            color: "#b8b8bf"
        }
        UiText {
            width: parent.width
            rawText: homePage.selected.title || "推荐"
            font.pixelSize: shell.compact ? 42 : 52
            font.weight: Font.DemiBold
            lineHeightMode: Text.FixedHeight
            lineHeight: font.pixelSize * 1.18
            wrapMode: Text.Wrap
            maximumLineCount: 2
            elide: Text.ElideRight
            color: "#f1f1f3"
        }
        UiText {
            width: Math.min(610, parent.width)
            rawText: homePage.selected.intro || ""
            font.pixelSize: 18
            lineHeightMode: Text.FixedHeight
            lineHeight: font.pixelSize * 1.7
            wrapMode: Text.Wrap
            maximumLineCount: 2
            elide: Text.ElideRight
            color: "#b8b8bf"
        }
    }
    Item {
        id: posterViewport
        x: shell.contentLeft - 25
        y: shell.designHeight - 350 + 160 * shell.navigationProgress
        opacity: 1 - shell.navigationProgress
        width: shell.designWidth - x
        height: 310
        WheelHandler {
            enabled: runtime.windowedInput
            onWheel: event => {
                const pixels = event.pixelDelta;
                const delta = pixels.x || pixels.y || event.angleDelta.x || event.angleDelta.y;
                const limit = Math.max(0, homePage.pageItems.length * 188 - 26 - posterViewport.width + 25);
                homePage.scroll = Math.max(0, Math.min(limit, homePage.scroll - delta));
                event.accepted = delta !== 0;
            }
        }
        TouchScroll {
            axis: "x"
            motion: scrollMotion
            value: homePage.scroll
            maximum: Math.max(0, homePage.pageItems.length * 188 - 26 - posterViewport.width + 25)
            animations: shell.animations
            onMoved: position => homePage.scroll = position
        }
        Row {
            x: 25 - scrollMotion.value
            spacing: 26
            Repeater {
                onItemAdded: homePage.delegatesCreated++
                onItemRemoved: homePage.delegatesRemoved++
                model: cardKeys
                delegate: Poster {
                    required property int index
                    item: homePage.pageItems[index] || {}
                    nav: homePage.nav
                    shell: homePage.shell
                    navId: "home-card-" + index
                    navOrder: 100 + index
                    home: true
                    renderingEnabled: !shell.cullCards || focused || (index >= homePage.firstResident && index <= homePage.lastResident)
                    lightTarget: index < homePage.selectedIndex ? .9 : index > homePage.selectedIndex ? .1 : .5
                    navEnabled: !shell.opened
                    onFocusedByRemote: homePage.focusCard(index)
                    onClicked: shell.enterPlayback(item, this, true)
                    direction: function (key) {
                        if (key === Qt.Key_Down)
                            return true;
                        if (key === Qt.Key_Up) {
                            nav.set("home-mute");
                            return true;
                        }
                        if (key === Qt.Key_Left && index === 0) {
                            shell.focusSidebar();
                            return true;
                        }
                        if (key === Qt.Key_Right || key === Qt.Key_Left) {
                            nav.set("home-card-" + Math.max(0, Math.min(homePage.pageItems.length - 1, index + (key === Qt.Key_Right ? 1 : -1))));
                            return true;
                        }
                        return false;
                    }
                }
            }
        }
    }
    Column {
        visible: app.loading || app.error !== ""
        x: shell.contentLeft
        y: Math.min(620, homePage.height * .54)
        width: Math.max(0, homePage.width - x - 64)
        spacing: 14
        UiText {
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            rawText: app.loading ? "正在加载推荐…" : app.error
            color: "#b8b8bf"
            font.pixelSize: 20
        }
        Action {
            visible: !app.loading && app.error !== ""
            anchors.horizontalCenter: parent.horizontalCenter
            nav: homePage.nav
            shell: homePage.shell
            navId: "home-retry"
            text: "重试"
            onClicked: app.load("home", null, true)
        }
    }
}
