import QtQuick
import ".."
import "../PopupPlacement.js" as Placement

Item {
    id: overlay
    anchors.fill: parent
    property var shell
    property var app
    property var nav
    property var spec: ({})
    property string layerName: "modal-1"
    property bool initialized: false
    property bool needsEntry: false
    readonly property real documentOffset: spec.licenseDocument ? body.offset : 0
    ListModel { id: optionRows }
    Timer {
        interval: 16
        repeat: true
        running: overlay.needsEntry && overlay.visible && !overlay.closing
        onTriggered: overlay.focusEntry()
    }
    function updateOptions() {
        const options = spec.options || [];
        while (optionRows.count > options.length) optionRows.remove(optionRows.count - 1);
        for (let i = 0; i < options.length; i++) {
            const o = options[i], row = {optionLabel:String(o.label || ""), optionSelected:o.selected===true,
                optionEnabled:o.enabled!==false, optionBusy:o.busy===true,
                optionDestructive:o.destructive===true, optionHeight:Number(o.height || 56)};
            if (i < optionRows.count) optionRows.set(i, row); else optionRows.append(row);
        }
    }
    onSpecChanged: if (initialized) updateOptions()
    function focusOption(index) {
        const options = spec.options || [];
        if (index<0 || index>=options.length || options[index].enabled===false) return false;
        if (spec.virtualOptions) { needsEntry=false; return virtualOptions.focusOption(index); }
        const focused=nav.set(layerName+"-option-"+index);
        if (focused) needsEntry=false;
        return focused;
    }
    function navigateOptions(key) {
        if (spec.virtualOptions && virtualOptions.logicalIndex>=0)
            return virtualOptions.move(virtualOptions.logicalIndex,key);
        return false;
    }
    function focusEntry() {
        if (!visible || closing) return;
        // Incubation and a queued initial focus must not undo a user move.
        const current=nav.find(nav.current);
        if (nav.layer===layerName && nav.usable(current)) {
            let ancestor=current;
            while (ancestor && ancestor!==overlay) ancestor=ancestor.parent;
            if (ancestor===overlay) {needsEntry=false;return;}
        }
        if (spec.licenseDocument) {
            if (nav.set(layerName + "-document")) needsEntry=false;
            return;
        }
        if (spec.input) {
            if (nav.set(layerName + "-input")) needsEntry=false;
            return;
        }
        if ((spec.cards || []).length) {
            if (nav.set(layerName + "-card-0")) needsEntry=false;
            return;
        }
        const options = spec.options || [], preferred = Math.max(0, Math.min(options.length-1, spec.focusIndex || 0));
        if (spec.virtualOptions && options.length) {
            let index=preferred;
            if (options[index].enabled===false) index=options.findIndex(o=>o.enabled!==false);
            if (index>=0) { virtualOptions.focusOption(index); needsEntry=false; return; }
        }
        if (options.length && options[preferred].enabled!==false) {
            if (nav.set(layerName + "-option-" + preferred)) needsEntry=false;
            return;
        }
        for (let i=0;i<options.length;i++) if(options[i].enabled!==false) {
            if (nav.set(layerName+"-option-"+i)) needsEntry=false;
            return;
        }
        if (nav.set(layerName + "-close")) needsEntry=false;
    }
    function prepare(nextSpec, nextLayer, nextZ) {
        panelMotion.stop();
        showTarget = 0;
        panelMotion.value = 0;
        panelMotion.velocity = 0;
        closing = false;
        afterClose = null;
        body.offset = 0;
        virtualOptions.reset();
        spec = nextSpec;
        inputValue = nextSpec.initial || "";
        layerName = nextLayer;
        z = nextZ;
        visible = true;
        enabled = true;
        needsEntry = true;
        showTarget = 1;
        Qt.callLater(focusEntry);
    }
    property bool closing: false
    property var afterClose: null
    property real showTarget: 0
    property real shown: panelMotion.value
    property string inputValue: spec.initial || ""
    property int columns: spec.columns || 2
    readonly property real panelWidth: Math.min(spec.width || 600, shell.designWidth - 32)
    readonly property bool anchored: !!spec.anchor
    readonly property real triggerGap: shell.compact ? 22 : 26
    readonly property var verticalPosition: Placement.vertical(shell.designHeight, spec.height || 600, spec.anchor, triggerGap)
    readonly property real panelHeight: verticalPosition.height
    readonly property bool reducedHeight: anchored && panelHeight < 260
    readonly property real panelY: verticalPosition.y
    property real panelX: {
        if (!anchored)
            return (shell.designWidth - panelWidth) / 2;
        let x = spec.anchor.x + spec.anchor.width / 2 - 30;
        if (x + panelWidth > (shell.designWidth - 16))
            x = spec.anchor.x + spec.anchor.width / 2 + 30 - panelWidth;
        return Math.max(16, Math.min((shell.designWidth - 16) - panelWidth, x));
    }
    function close(done) {
        if (closing)
            return;
        afterClose = done || null;
        needsEntry = false;
        closing = true;
        showTarget = 0;
        if (shown <= .002) Qt.callLater(finishWhenHidden);
    }
    function fire(option) {
        if (option.enabled === false)
            return;
        const value = inputValue;
        if (option.close !== false)
            shell.closePanel(() => {
                if (option.action)
                    option.action(value);
            });
        else if (option.action)
            option.action(value);
    }
    Component.onCompleted: {
        initialized = true;
        updateOptions();
        if (visible) {
            needsEntry = true;
            showTarget = 1;
            Qt.callLater(focusEntry);
        }
    }
    SpringValue {
        id: panelMotion
        objectName: runtime.probeEnabled ? "panel-" + (overlay.spec.cacheKey || overlay.spec.title || overlay.layerName) : ""
        target: overlay.showTarget
        response: overlay.closing ? .19 : .24
        damping: 1
        animations: overlay.shell.animations
    }
    // Finish on presentation opacity, not on a wall clock that could
    // expire before the renderer shows the last frame.
    function finishWhenHidden() {
        if (!closing || shown > .002) return;
        const done = afterClose;
        afterClose = null;
        shell.finishClosePanel(overlay);
        if (done) Qt.callLater(done);
    }
    onShownChanged: if (closing && shown <= .002) Qt.callLater(finishWhenHidden)

    Rectangle {
        anchors.fill: parent
        color: "black"
        opacity: overlay.anchored ? 0 : .32 * overlay.shown
        TapHandler {
            onTapped: eventPoint => {
                const p = eventPoint.position;
                if (p.x < panel.x || p.x > panel.x + panel.width || p.y < panel.y || p.y > panel.y + panel.height)
                    overlay.shell.closePanel();
            }
        }
    }
    Item {
        id: panel
        x: overlay.panelX
        y: overlay.panelY
        width: overlay.panelWidth
        height: overlay.panelHeight
        readonly property real cornerRadius: 42
        readonly property real closeInset: 12
        opacity: Math.max(0, Math.min(1, overlay.shown))
        visible: opacity > 0
        transform: Scale {
            origin.x: overlay.anchored ? Math.max(0, Math.min(panel.width, overlay.spec.anchor.x + overlay.spec.anchor.width / 2 - panel.x)) : panel.width / 2
            origin.y: overlay.verticalPosition.edge
            xScale: .06 + .94 * overlay.shown
            yScale: .06 + .94 * overlay.shown
        }
        Surface {
            id: panelSurface
            sceneWidth: shell.designWidth
            sceneHeight: shell.designHeight
            anchors.fill: parent
            cornerRadius: panel.cornerRadius
            sourceTexture: shell.panelMaterialA
            sourceTexture2: shell.panelMaterialB
            materialMix: shell.materialWeight
            sampleReady: shell.materialReady
            sampleScene: shell.canvas
            frosted: shell.frosted
        }
        UiText {
            x: 20
            y: overlay.reducedHeight ? 22 : 34
            width: (licensePager.visible ? licensePager.x - 24 : parent.width - 100) - x
            rawText: overlay.spec.title || ""
            color: "#f1f1f3"
            font.pixelSize: 24
            font.weight: Font.DemiBold
            elide: Text.ElideRight
        }
        Action {
            id: licensePager
            visible: !!overlay.spec.licenseDocument
            x: closeButton.x - width - 12
            y: (closeButton.height - height) / 2 + closeButton.y
            width: 220
            height: 46
            nav: overlay.nav
            shell: overlay.shell
            navId: overlay.layerName + "-document"
            navLayer: overlay.layerName
            text: body.offset >= body.scrollLimit ? "返回顶部" : "确认键翻页 · ↑↓ 滚动"
            fontSize: 16
            segment: true
            blendSurface: panelSurface
            function scrollBy(distance) {
                body.offset = Math.max(0, Math.min(body.scrollLimit, body.offset + distance));
            }
            direction: key => {
                if (key !== Qt.Key_Up && key !== Qt.Key_Down)
                    return false;
                scrollBy(key === Qt.Key_Up ? -110 : 110);
                return true;
            }
            onClicked: {
                if (body.offset >= body.scrollLimit)
                    body.offset = 0;
                else
                    scrollBy(body.height - 65);
            }
        }
        Action {
            id: closeButton
            x: panel.width - panel.closeInset - width
            y: panel.closeInset
            width: overlay.reducedHeight ? 44 : 2 * (panel.cornerRadius - panel.closeInset)
            height: width
            radius: width / 2
            nav: overlay.nav
            shell: overlay.shell
            navId: overlay.layerName + "-close"
            navLayer: overlay.layerName
            navOrder: -1
            text: "×"
            segment: true
            blendSurface: panelSurface
            fontSize: 34
            onClicked: shell.closePanel()
        }
        ScrollPage {
            id: body
            // Keep the clip around the scroll contents, but not around the
            // focused button's larger presentation and soft shadow.
            horizontalOverflow: 44
            topOverflow: overlay.spec.licenseDocument ? 0 : 40
            bottomOverflow: overlay.spec.licenseDocument ? 0 : 40
            x: 36
            y: overlay.reducedHeight ? 66 : 102
            width: parent.width - 2 * x
            height: Math.max(1, parent.height - y - (overlay.reducedHeight ? 16 : 26))
            animations: shell.animations
            topPadding: 0
            bottomPadding: 24
            spacing: overlay.reducedHeight ? 8 : 18
            UiText {
                id: subtitle
                visible: !!overlay.spec.subtitle
                width: parent.width
                rawText: overlay.spec.countdown && shell.endRemaining >= 0 ? shell.endRemaining + " 秒后播放下一部" : overlay.spec.subtitle || ""
                font.pixelSize: 16
                lineHeightMode: Text.FixedHeight
                lineHeight: font.pixelSize * 1.45
                color: "#b8b8bf"
                wrapMode: Text.Wrap
            }
            UiText {
                visible: !!overlay.spec.message
                width: parent.width
                rawText: overlay.spec.message || ""
                font.pixelSize: 20
                lineHeightMode: Text.FixedHeight
                lineHeight: font.pixelSize * 1.5
                color: overlay.spec.error ? "#ffb5af" : "#f1f1f3"
                wrapMode: Text.Wrap
            }
            Text {
                visible: !!overlay.spec.licenseDocument
                width: parent.width
                text: overlay.spec.licenseDocument || ""
                textFormat: Text.PlainText
                wrapMode: Text.Wrap
                font.pixelSize: 18
                lineHeight: 1.26
                color: "#f1f1f3"
            }
            Image {
                visible: !!overlay.spec.image
                source: overlay.spec.image || ""
                width: parent.width
                height: Math.min(470, parent.width)
                fillMode: Image.PreserveAspectFit
                asynchronous: true
            }
            Loader {
                active: !!overlay.spec.input
                visible: active
                width: parent.width
                height: active ? 64 : 0
                sourceComponent: SearchBox {
                    suggestEnabled: false
                    placeholder: overlay.spec.digits ? "输入数字" : "请输入内容"
                    inputLabel: overlay.spec.title || placeholder
                    digits: !!overlay.spec.digits
                    maxLength: overlay.spec.digits ? 32 : 500
                    nav: overlay.nav
                    shell: overlay.shell
                    app: overlay.app
                    navId: overlay.layerName + "-input"
                    navLayer: overlay.layerName
                    width: parent.width
                    value: overlay.inputValue
                    reveal: body.reveal
                    onValueChanged: overlay.inputValue = value
                    onSubmitted: text => {
                        overlay.inputValue = text;
                        const option = (overlay.spec.options || []).find(x => x.primary);
                        if (option)
                            overlay.fire(option);
                    }
                }
            }
            Flow {
                visible: !!overlay.spec.digits
                spacing: 10
                width: parent.width
                Repeater {
                    model: overlay.spec.digits ? ["1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "⌫"] : []
                    delegate: Action {
                        required property string modelData
                        required property int index
                        nav: overlay.nav
                        shell: overlay.shell
                        navId: overlay.layerName + "-key-" + index
                        navLayer: overlay.layerName
                        width: 90
                        height: 54
                        flat: true
                        text: modelData
                        reveal: body.reveal
                        onClicked: overlay.inputValue = modelData === "⌫" ? overlay.inputValue.slice(0, -1) : (overlay.inputValue + modelData).slice(0, 32)
                    }
                }
            }
            Loader {
                active: !!overlay.spec.discussion
                width: parent.width
                sourceComponent: Component {
                    Discussion {
                        app: overlay.app
                        shell: overlay.shell
                        nav: overlay.nav
                        navLayer: overlay.layerName
                        comment: overlay.spec.parentComment || null
                        reveal: body.reveal
                    }
                }
            }
            Grid {
                visible: !overlay.spec.cardsHorizontal
                columns: overlay.spec.cardColumns || 4
                columnSpacing: 20
                rowSpacing: 25
                width: parent.width
                Repeater {
                    model: overlay.spec.cardsHorizontal ? [] : overlay.spec.cards || []
                    delegate: Poster {
                        required property var modelData
                        required property int index
                        nav: overlay.nav
                        shell: overlay.shell
                        navId: overlay.layerName + "-card-" + index
                        navLayer: overlay.layerName
                        navOrder: index
                        item: modelData
                        width: (body.width - ((overlay.spec.cardColumns || 4) - 1) * 20) / (overlay.spec.cardColumns || 4)
                        reveal: body.reveal
                        onClicked: {
                            const item = modelData, callback = overlay.spec.onSelect;
                            overlay.shell.closePanel(() => {
                                if (callback)
                                    callback(item);
                            });
                        }
                    }
                }
            }
            FocusViewport {
                id: cardStrip
                visible: !!overlay.spec.cardsHorizontal
                width: parent.width
                height: 320
                horizontalBleed: 28
                property real offset: 0
                SpringValue {
                    id: stripMotion
                    target: cardStrip.offset
                    response: .38
                    damping: 1
                    animations: overlay.shell.animations
                }
                Row {
                    x: -stripMotion.value
                    spacing: 14
                    Repeater {
                        model: overlay.spec.cardsHorizontal ? overlay.spec.cards || [] : []
                        delegate: Poster {
                            required property var modelData
                            required property int index
                            nav: overlay.nav
                            shell: overlay.shell
                            navId: overlay.layerName + "-card-" + index
                            navLayer: overlay.layerName
                            navOrder: index
                            item: modelData
                            width: 144
                            height: 320
                            reveal: function (node) {
                                const x = node.x;
                                if (x < cardStrip.offset)
                                    cardStrip.offset = x;
                                else if (x + node.width > cardStrip.offset + cardStrip.width)
                                    cardStrip.offset = x + node.width - cardStrip.width;
                            }
                            onClicked: {
                                const item = modelData, callback = overlay.spec.onSelect;
                                overlay.shell.closePanel(() => {
                                    if (callback)
                                        callback(item);
                                });
                            }
                        }
                    }
                }
            }
            OptionGrid {
                id: virtualOptions
                visible: !!overlay.spec.virtualOptions
                width: parent.width
                height: Math.min(contentHeight, Math.max(68, body.height
                    - (subtitle.visible ? subtitle.height + body.spacing : 0)
                    - (overlay.reducedHeight ? 0 : 24)))
                model: overlay.spec.virtualOptions ? optionRows : null
                columns: overlay.columns
                nav: overlay.nav
                shell: overlay.shell
                layerName: overlay.layerName
                onChosen: index => overlay.fire((overlay.spec.options || [])[index])
            }
            Grid {
                visible: !overlay.spec.virtualOptions
                columns: overlay.columns
                columnSpacing: 12
                rowSpacing: 12
                width: parent.width
                Repeater {
                    model: overlay.spec.virtualOptions ? null : optionRows
                    delegate: Loader {
                        id: optionCell
                        asynchronous: true
                        required property int index
                        required property string optionLabel
                        required property bool optionSelected
                        required property bool optionEnabled
                        required property bool optionBusy
                        required property bool optionDestructive
                        required property real optionHeight
                        width: (body.width - (overlay.columns - 1) * 12) / overlay.columns
                        height: optionHeight
                        z: item && item.focused ? 1 : 0
                        sourceComponent: Action {
                            width: optionCell.width
                            height: optionCell.height
                            nav: overlay.nav
                            shell: overlay.shell
                            navId: overlay.layerName + "-option-" + optionCell.index
                            navLayer: overlay.layerName
                            navOrder: optionCell.index
                            text: optionCell.optionLabel
                            flat: true
                            choice: true
                            selected: optionCell.optionSelected
                            enabled: optionCell.optionEnabled && !shell.libraryBusy
                            busy: optionCell.optionBusy
                            destructive: optionCell.optionDestructive
                            reveal: body.reveal
                            onClicked: overlay.fire((overlay.spec.options || [])[optionCell.index])
                        }
                    }
                }
            }
        }
    }
}
