import QtQuick
import QtQuick.Effects

Item {
    id: card
    required property var item
    property var nav
    property var shell
    property string navId: ""
    property string navLayer: "page"
    property int navOrder: 100
    property bool navEnabled: true
    property var direction: null
    property var reveal: null
    property bool home: false
    property string subtitle: ""
    property string status: ""
    property bool holdLayer: false
    readonly property bool directCover: !!shell && shell.directPoster && !home && !holdLayer
                                        && image.status === Image.Ready
    readonly property bool hasPosterLayer: face.visible && !directCover
    component CoverShade: ShaderEffect {
        property var source
        property vector2d elementSize: Qt.vector2d(face.width, face.height)
        property real radius: 14
        property real intensity: card.emphasis
        property real lightX: card.lightX
        property real imageAspect: 0
        property real watchFraction: 0
        fragmentShader: "qrc:/shaders/card.frag.qsb"
    }
    property bool renderingEnabled: true
    property bool fallbackUsed: false
    onItemChanged: fallbackUsed = false
    property bool armed: false
    property real emphasis: emphasisMotion.value
    property real lightX: lightMotion.value
    property real lightTarget: .5
    property bool focused: nav && nav.current === navId && nav.layer === navLayer
    property alias face: face
    property real coverAspect: image.implicitHeight > 0 ? Math.max(.5, Math.min(1.5, image.implicitWidth / image.implicitHeight)) : 2 / 3
    signal clicked
    signal focusedByRemote
    width: 162
    height: home ? 300 : width * 1.5 + 98
    function activate() {
        clicked();
    }
    SpringValue {
        id: emphasisMotion
        objectName: runtime.probeEnabled ? "card-" + card.navId : ""
        target: card.focused ? 1 : 0
        response: .22
        damping: .92
        animations: card.shell ? card.shell.animations : true
    }
    SpringValue {
        id: lightMotion
        target: card.focused ? .5 : card.lightTarget
        response: .42
        damping: 1
        animations: card.shell ? card.shell.animations : true
    }
    Item {
        id: face
        readonly property real transitionRadius: 14 * scale
        readonly property real transitionHighlight: card.emphasis
        readonly property real transitionLightX: card.lightX
        readonly property string source: String(image.source)
        visible: card.renderingEnabled || card.shell && card.shell.morphCard === card
        width: card.width
        height: card.home ? card.width + (card.width / card.coverAspect - card.width) * card.emphasis : card.width * 1.5
        y: card.home ? card.height - height : 0
        scale: (1 + .1 * card.emphasis) * (card.armed ? .97 : 1)
        transformOrigin: card.home ? Item.Bottom : Item.Center
        opacity: card.shell ? card.shell.sourceCoverOpacity(face) : 1
        ShaderEffect {
            x: -32
            y: -24
            width: face.width + 64
            height: face.height + 64
            visible: card.emphasis > .001
            property vector2d elementSize: Qt.vector2d(face.width, face.height)
            property real radius: 14
            property real strength: .26 * card.emphasis
            property real sigma: 11
            fragmentShader: "qrc:/shaders/shadow.frag.qsb"
        }
        Item {
            anchors.fill: parent
            layer.enabled: card.hasPosterLayer || card.holdLayer
            layer.live: !card.holdLayer || face.visible
            layer.textureSize: Qt.size(Math.ceil(card.width * 1.5), Math.ceil((card.home ? card.width / card.coverAspect : face.height) * 1.5))
            layer.effect: CoverShade {}
            Image {
                id: image
                visible: !card.directCover
                anchors.fill: parent
                source: card.renderingEnabled || card.shell && card.shell.morphCard === card ? (card.fallbackUsed ? card.item.cover_fallback : card.shell.app.cover(card.item)) || "" : ""
                sourceSize.width: Math.ceil(card.width * 2)
                fillMode: Image.PreserveAspectCrop
                asynchronous: true
                onStatusChanged: if (status === Image.Error && card.item.cover_fallback && !card.fallbackUsed)
                    card.fallbackUsed = true
            }
            Rectangle {
                anchors.fill: parent
                color: "#222"
                visible: image.status === Image.Error || image.status === Image.Null
                UiText {
                    anchors.centerIn: parent
                    rawText: card.item.title || ""
                    width: parent.width - 20
                    wrapMode: Text.Wrap
                    color: "#b8b8bf"
                    font.pixelSize: 16
                }
            }
            Rectangle {
                anchors.fill: parent
                visible: card.home
                gradient: Gradient {
                    GradientStop {
                        position: .25
                        color: "transparent"
                    }
                    GradientStop {
                        position: .57
                        color: "#7a000000"
                    }
                    GradientStop {
                        position: 1
                        color: "#d6000000"
                    }
                }
            }
            Column {
                x: 10
                width: parent.width - 20
                anchors.bottom: parent.bottom
                anchors.bottomMargin: 10
                spacing: 4
                visible: card.home
                UiText {
                    width: parent.width
                    rawText: card.item.title || ""
                    font.pixelSize: 21
                    font.weight: Font.DemiBold
                    color: "#f1f1f3"
                    wrapMode: Text.Wrap
                    maximumLineCount: 2
                    elide: Text.ElideRight
                }
                UiText {
                    rawText: "全" + (card.item.episode_count || 0) + "集"
                    color: "#e0e0e0"
                    font.pixelSize: 17
                }
            }
            Rectangle {
                visible: !card.directCover && !card.item.resume_completed && card.item.resume_position > 0
                anchors.bottom: parent.bottom
                height: 3
                width: parent.width * Math.min(1, (card.item.resume_position || 0) / Math.max(1, card.item.resume_duration || 120))
                color: "white"
            }
        }
        CoverShade {
            anchors.fill: parent
            visible: card.directCover
            source: visible ? image : null
            watchFraction: card.item.resume_completed ? 0 : Math.min(1, (card.item.resume_position || 0) / Math.max(1, card.item.resume_duration || 120))
            imageAspect: image.implicitWidth / Math.max(1, image.implicitHeight)
        }
    }
    Column {
        y: card.width * 1.5 + 12
        width: card.width
        spacing: 6
        visible: !card.home
        UiText {
            width: parent.width
            rawText: card.item.title || ""
            font.pixelSize: 18
            font.weight: Font.DemiBold
            color: "#f1f1f3"
            maximumLineCount: 2
            elide: Text.ElideRight
            wrapMode: Text.Wrap
        }
        UiText {
            width: parent.width
            rawText: card.subtitle || (card.item.resume_episode ? (card.item.resume_completed && card.item.resume_episode >= card.item.episode_count ? "已看完 · 全" + card.item.episode_count + "集" : "继续第" + (card.item.resume_completed ? card.item.resume_episode + 1 : card.item.resume_episode) + "集" + (!card.item.resume_completed && card.item.resume_position > 0 ? " · " + card.shell.time(card.item.resume_position * 1000) : "")) : "全" + (card.item.episode_count || 0) + "集")
            color: card.item.resume_episode ? "#eeeeef" : "#b8b8bf"
            font.pixelSize: card.item.resume_episode ? 17 : 14
            font.weight: card.item.resume_episode ? Font.DemiBold : Font.Normal
            elide: Text.ElideRight
        }
        UiText {
            visible: card.status !== ""
            rawText: card.status
            font.pixelSize: 14
            color: "#b8b8bf"
        }
    }
    TapHandler {
        onTapped: {
            card.nav.set(card, true);
            card.activate();
        }
    }
    Keys.onPressed: event => {
        card.nav.key(event);
        event.accepted = true;
    }
    Keys.onReleased: event => {
        card.nav.release(event);
        event.accepted = true;
    }
    Accessible.role: Accessible.Button
    Accessible.name: (item.title || "") + "，全" + (item.episode_count || 0) + "集"
    Component.onCompleted: nav.register(card)
    Component.onDestruction: if (nav)
        nav.unregister(card)
}
