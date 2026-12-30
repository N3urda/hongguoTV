import QtQuick
import "../Ranking.js" as Rank
import "../InteractionTint.js" as Tint

Item {
    id: card
    required property var shell
    required property var nav
    required property var app
    required property var item
    required property int index
    required property var reveal
    property string board: ""
    property bool renderingEnabled: true
    property bool dense: width < 440
    readonly property bool short: height < 144
    signal navigate(int key, bool fromDetails)
    signal rowFocused
    signal playRequested(var face)
    signal detailRequested
    signal actorRequested
    signal reservationRequested
    readonly property int position: Rank.position(item, index)
    readonly property var mainAction: Rank.primary(item)
    readonly property bool hasDetails: !!item.series_id && mainAction.kind !== "actor" && mainAction.kind !== "detail"
    readonly property string title: Rank.clean(item.title) || "未命名短剧"
    readonly property string boardMetric: Rank.metric(item, board)
    readonly property string metadata: Rank.metadata(item)
    readonly property string contextLine: mainAction.kind === "play" ? metadata
        : mainAction.label + (metadata ? " · " + metadata : "")
    readonly property bool hasFocus: mainButton.focused || detailButton.focused
    readonly property real inset: dense ? 12 : 18
    readonly property real gutter: dense ? 10 : 16
    readonly property real corner: dense ? 24 : 32
    readonly property real coverCorner: dense ? 10 : 14
    readonly property real detailsWidth: dense ? 52 : 90
    readonly property real focusValue: focusMotion.value
    readonly property bool darkInk: Tint.darkInk(focusValue)
    readonly property var face: cover
    z: hasFocus ? 1 : 0
    SpringValue {
        id: focusMotion
        target: mainButton.focused ? 1 : mainButton.pressed ? .60 : 0
        response: .27
        damping: 1
        animations: card.shell.animations && card.visible
    }
    Rectangle {
        anchors.fill: parent
        radius: card.corner
        readonly property var tint: Tint.layers(false, card.focusValue)
        readonly property real tone: Tint.channel(19 / 255, tint[0], tint[1])
        color: Qt.rgba(tone, tone, tone, 1)
        // The primary card and the nested detail action each have their own
        // focus state. Focusing Details never highlights both at once.
        border.width: mainButton.focused ? 1 : 0
        border.color: "#909094"
    }
    Action {
        id: mainButton
        nav: card.nav
        shell: card.shell
        navId: "catalog-card-" + card.index
        accessibleLabel: "第" + card.position + "名，" + card.title + (card.boardMetric ? "，" + card.boardMetric : "")
            + (card.metadata ? "，" + card.metadata : "") + "，" + card.mainAction.label
        navOrder: 100 + card.index * 2
        width: card.width - (card.hasDetails ? card.detailsWidth + card.inset : 0)
        height: card.height
        radius: card.corner
        segment: true
        showFocusShadow: false
        focusScale: 1
        pressScale: 1
        reveal: function () { card.reveal(card); }
        direction: function(key) { card.navigate(key,false); return true; }
        onFocusedByRemote: card.rowFocused()
        onClicked: {
            switch (card.mainAction.kind) {
                case "actor": card.actorRequested(); break;
                case "reserve": card.reservationRequested(); break;
                case "detail": card.detailRequested(); break;
                default: card.playRequested(cover); break;
            }
        }
        UiText {
            id: rankNumber
            x: card.inset
            anchors.verticalCenter: parent.verticalCenter
            width: card.dense ? 36 : 46
            rawText: String(card.position)
            font.pixelSize: card.dense ? (card.position > 99 ? 20 : 29) : card.position > 99 ? 25 : 36
            font.weight: Font.DemiBold
            font.features: ({"tnum": 1})
            horizontalAlignment: Text.AlignHCenter
            color: card.darkInk ? "#232326" : card.position <= 3 ? "#e7d2aa" : "#b8b8bf"
        }
        Item {
            id: cover
            x: rankNumber.x + rankNumber.width + card.gutter
            anchors.verticalCenter: parent.verticalCenter
            width: card.short ? 68 : card.dense ? 66 : 82
            height: width * 1.5
            scale: 1 + .034 * card.focusValue
            readonly property real transitionRadius: card.coverCorner * scale
            readonly property string source: String(coverTexture.source)
            property bool failedPrimary: false
            opacity: card.shell.sourceCoverOpacity(cover)
            Rectangle {
                anchors.fill: parent
                radius: card.coverCorner
                color: "#272727"
                visible: coverTexture.status !== Image.Ready
            }
            Image {
                id: coverTexture
                visible: false
                asynchronous: true
                sourceSize.width: 176
                source: !card.renderingEnabled ? "" : cover.failedPrimary && card.item.cover_fallback
                    ? card.item.cover_fallback : card.app.cover(card.item)
                onStatusChanged: if (status === Image.Error && card.item.cover_fallback) cover.failedPrimary = true
            }
            ShaderEffect {
                anchors.fill: parent
                visible: coverTexture.status === Image.Ready
                property var source: coverTexture
                property vector2d elementSize: Qt.vector2d(width, height)
                property real cornerRadius: card.coverCorner
                property real imageAspect: coverTexture.implicitWidth / Math.max(1, coverTexture.implicitHeight)
                fragmentShader: "qrc:/shaders/rank_cover.frag.qsb"
            }
        }
        Column {
            id: information
            x: cover.x + cover.width + card.gutter
            anchors.verticalCenter: parent.verticalCenter
            width: Math.max(0, mainButton.width - x - card.gutter)
            spacing: card.short ? 4 : 6
            UiText {
                width: parent.width
                rawText: card.title
                font.pixelSize: card.short ? 22 : card.dense ? 23 : 28
                font.weight: Font.DemiBold
                wrapMode: Text.Wrap
                maximumLineCount: 2
                elide: Text.ElideRight
                color: card.darkInk ? "#161618" : "#f1f1f3"
            }
            UiText {
                visible: rawText !== ""
                width: parent.width
                rawText: card.boardMetric
                font.pixelSize: card.dense ? 16 : 20
                font.weight: Font.DemiBold
                color: card.darkInk ? "#333337" : "#e3e3e8"
                elide: Text.ElideRight
            }
            UiText {
                visible: rawText !== ""
                width: parent.width
                rawText: card.contextLine
                font.pixelSize: card.dense ? 15 : 17
                color: card.darkInk ? "#45454a" : "#b8b8bf"
                elide: Text.ElideRight
            }
        }
    }
    Action {
        id: detailButton
        visible: card.hasDetails
        nav: card.nav
        shell: card.shell
        navId: "rank-detail-" + card.index
        navOrder: mainButton.navOrder + 1
        anchors.right: parent.right
        anchors.rightMargin: card.inset
        anchors.verticalCenter: parent.verticalCenter
        width: card.detailsWidth
        height: 52
        flat: true
        showFocusShadow: false
        text: card.dense ? "›" : "详情"
        accessibleLabel: card.title + "，详情"
        fontSize: card.dense ? 30 : 19
        reveal: function () { card.reveal(card); }
        direction: function(key) { card.navigate(key,true); return true; }
        onFocusedByRemote: card.rowFocused()
        onClicked: card.detailRequested()
    }
    onItemChanged: cover.failedPrimary = false
}
