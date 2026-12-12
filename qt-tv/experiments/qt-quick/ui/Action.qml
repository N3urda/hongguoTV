import QtQuick
import "../InteractionTint.js" as Tint

Item {
    id: button
    property var nav
    property var shell
    property string navId: ""
    property string navLayer: "page"
    property int navOrder: 0
    property bool navEnabled: true
    property var direction: null
    property var reveal: null
    property string text: ""
    property string accessibleLabel: ""
    property string status: ""
    property string icon: ""
    property real iconSize: 28
    property string accessory: ""
    property bool selected: false
    property bool flat: false
    property bool choice: false
    property bool cardRole: false
    property real focusScale: navLayer === "sidebar" ? 1 : cardRole ? 1.06 : 1.045
    property real focusIconScale: 1
    property real pressScale: .97
    property bool showFocusShadow: true
    property bool armed: false
    readonly property bool pressed: armed || tap.pressed
    property bool segment: false
    property var blendSurface: null
    readonly property bool hasState: selected || focused || emphasis > .001
    readonly property bool glassSegment: segment && !!blendSurface && blendSurface.frosted
    readonly property bool hasOwnSurface: !flat && !segment && !!shell
    readonly property bool onGlass: glassSegment || hasOwnSurface && shell.frosted
    readonly property var tint: Tint.layers(selected, emphasis)
    readonly property bool darkInk: Tint.darkInk(emphasis)
    readonly property color foreground: darkInk ? "#161618" : "#f1f1f3"
    readonly property color secondaryInk: darkInk ? "#45454a" : "#b8b8bf"
    property bool busy: false
    property bool destructive: false
    property real radius: Math.min(width, height) / 2
    property real fontSize: 20
    property real horizontalPadding: choice ? 28 : segment ? 24 : 18
    property real lightX: .5
    readonly property var materialCoordinates: materialLoader.item ? materialLoader.item.materialCoordinates : null
    property real emphasis: focusMotion.value
    readonly property bool focused: visible && enabled && nav && nav.current === navId && nav.layer === navLayer
    readonly property bool pointerHover: hover.hovered
    HoverHandler {
        id: hover
        enabled: runtime.windowedInput && button.enabled
        acceptedDevices: PointerDevice.Mouse | PointerDevice.TouchPad | PointerDevice.Stylus
        cursorShape: Qt.PointingHandCursor
    }
    readonly property bool animations: visible && (shell ? shell.animations : true)
    onVisibleChanged: if (nav && !visible)
        nav.repair(button)
    onEnabledChanged: if (nav && !enabled)
        nav.repair(button)
    signal clicked
    signal focusedByRemote
    function activate() {
        if (enabled && !busy)
            clicked();
    }
    implicitWidth: Math.max(height, label.implicitWidth + horizontalPadding * 2 + (icon !== "" ? 36 : 0))
    implicitHeight: 60
    width: implicitWidth
    height: implicitHeight
    opacity: enabled ? 1 : .36
    scale: sizeMotion.value
    SpringValue {
        id: sizeMotion
        target: button.pressed ? button.pressScale : button.focused ? button.focusScale : 1
        response: .24
        damping: 1
        animations: button.animations
    }
    SpringValue {
        id: focusMotion
        target: button.focused ? 1 : button.pointerHover ? .26 : 0
        response: .24
        damping: 1
        animations: button.animations
    }
    ShaderEffect {
        x: -32
        y: -27
        width: button.width + 64
        height: button.height + 64
        visible: button.showFocusShadow && !button.onGlass && button.emphasis > .001
        property vector2d elementSize: Qt.vector2d(button.width, button.height)
        property real radius: button.radius
        property real strength: .14 * button.emphasis
        property real sigma: 9
        fragmentShader: "qrc:/shaders/shadow.frag.qsb"
    }
    Rectangle {
        anchors.fill: parent
        radius: button.radius
        visible: !button.hasOwnSurface && (!button.segment || !button.glassSegment && button.hasState && !!button.blendSurface)
        readonly property real base: (button.cardRole ? 15 : 28) / 255
        readonly property real toned: Tint.channel(base, button.tint[0], button.tint[1])
        color: Qt.rgba(toned, toned, toned, 1)
    }
    Loader {
        id: materialLoader
        anchors.fill: parent
        active: button.hasOwnSurface || button.glassSegment && button.hasState
        sourceComponent: Surface {
            underlay: button.segment ? button.blendSurface : null
            sourceTexture: underlay ? underlay.sourceTexture : button.shell.materialA
            sourceTexture2: underlay ? underlay.sourceTexture2 : button.shell.materialB
            materialMix: underlay ? underlay.materialMix : button.shell.materialWeight
            sampleReady: underlay ? underlay.sampleReady : button.shell.materialReady
            sampleScene: button.shell.canvas
            sceneWidth: button.shell.designWidth
            sceneHeight: button.shell.designHeight
            cornerRadius: button.radius
            frosted: button.shell.frosted
            stateLayers: Qt.vector2d(button.tint[0], button.tint[1])
            panel: false
        }
    }
    ShaderEffect {
        anchors.fill: parent
        visible: button.cardRole && button.emphasis > .001
        property vector2d elementSize: Qt.vector2d(width, height)
        property real radius: button.radius
        property real strength: button.emphasis
        fragmentShader: "qrc:/shaders/card_frame.frag.qsb"
    }
    ControlGlyph {
        dark: button.darkInk
        visible: button.icon !== ""
        source: button.icon === "" ? "" : "../assets/" + button.icon + ".svg"
        width: button.iconSize
        height: width
        // Follow the existing focus spring without resizing the SVG or
        // adding layout work on each animation frame.
        scale: 1 + (button.focusIconScale - 1) * Math.max(0, Math.min(1, button.emphasis))
        sourceSize: button.focusIconScale > 1 ? Qt.size(80, 80) : Qt.size(0, 0)
        x: button.text === "" ? (parent.width - width) / 2 : button.horizontalPadding
        y: (parent.height - height) / 2
    }
    ControlGlyph {
        dark: button.darkInk
        x: 10
        anchors.verticalCenter: parent.verticalCenter
        visible: button.selected && button.enabled && button.choice
        source: button.choice ? "../assets/check.svg" : ""
        width: 18
        height: 18
        sourceSize: Qt.size(36, 36)
    }
    Image {
        visible: !button.enabled && button.choice
        x: 10
        anchors.verticalCenter: parent.verticalCenter
        width: 18
        height: 18
        source: "../assets/lock.svg"
    }
    Column {
        id: label
        anchors.centerIn: parent
        anchors.horizontalCenterOffset: button.accessory !== "" ? -12 : button.icon !== "" && button.text !== "" ? 16 : 0
        spacing: 4
        UiText {
            anchors.horizontalCenter: parent.horizontalCenter
            rawText: button.busy ? "正在加载…" : button.text
            color: button.destructive ? (button.darkInk ? "#78221d" : button.onGlass ? "#ffe0dc" : "#ffb5af")
                : button.status !== "" && !button.onGlass ? (button.darkInk ? button.secondaryInk : "#c4c4ca") : button.foreground
            font.pixelSize: button.status !== "" ? 13 : button.fontSize
            font.weight: Font.Medium
        }
        UiText {
            anchors.horizontalCenter: parent.horizontalCenter
            visible: button.status !== ""
            rawText: button.status
            color: button.foreground
            font.pixelSize: 22
            font.weight: Font.DemiBold
        }
    }
    ControlGlyph {
        dark: button.darkInk
        visible: button.accessory !== ""
        source: button.accessory ? "../assets/arrow-" + button.accessory + ".svg" : ""
        width: 18
        height: 18
        x: (button.width + label.width) / 2 - 6
        y: (button.height - height) / 2 + (button.status !== "" ? 10 : 0)
    }
    TapHandler {
        id: tap
        onTapped: {
            button.nav.set(button, true);
            button.activate();
        }
    }
    Keys.onPressed: event => {
        button.nav.key(event);
        event.accepted = true;
    }
    Keys.onReleased: event => {
        button.nav.release(event);
        event.accepted = true;
    }
    Accessible.role: Accessible.Button
    Accessible.name: button.accessibleLabel || button.text + (button.status ? ", " + button.status : "")
    Accessible.focused: focused
    Accessible.onPressAction: activate()
    Component.onCompleted: if (nav)
        nav.register(button)
    Component.onDestruction: if (nav)
        nav.unregister(button)
}
