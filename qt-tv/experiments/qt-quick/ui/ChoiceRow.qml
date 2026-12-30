import QtQuick

Item {
    id: row
    property var nav
    property var shell
    property string navPrefix: "choice"
    property string navLayer: "page"
    property string label: ""
    property var options: []
    property var visibleOptions: []
    property bool optionsReady: false
    function syncVisibleOptions() {
        if (optionsReady && visible) visibleOptions = options;
    }
    onOptionsChanged: syncVisibleOptions()
    onVisibleChanged: syncVisibleOptions()
    Component.onCompleted: { optionsReady = true; syncVisibleOptions(); }
    Connections {
        target: row.shell
        function onLazyChoicesChanged() { row.syncVisibleOptions(); }
    }
    property string value: ""
    property var reveal: null
    property var keyHandler: null
    property bool flat: true
    property bool segmented: false
    property bool centered: false
    property real optionHeight: segmented ? 60 : 56
    property real offset: 0
    signal chosen(string value)
    width: parent ? parent.width : 1000
    height: optionHeight + 16
    UiText {
        width: 100
        anchors.verticalCenter: parent.verticalCenter
        rawText: row.label
        color: "#b8b8bf"
        font.pixelSize: 16
    }
    FocusViewport {
        id: choiceViewport
        x: row.label !== "" ? 100 : 0
        width: parent.width - x
        height: parent.height
        horizontalBleed: row.label ? 0 : 20
        Row {
            id: choices
            readonly property real start: row.centered ? Math.max(8, (parent.width - width) / 2) : 8
            readonly property real limit: Math.max(0, width + 2 * start - parent.width)
            x: start - Math.min(limit, offsetMotion.value)
            y: 8
            spacing: 14
            Repeater {
                // Build on first reveal, then retain the last visible options.
                // A hidden route must not rebuild when another schema arrives.
                model: row.shell && row.shell.lazyChoices ? row.visibleOptions : row.options
                delegate: Action {
                    required property var modelData
                    required property int index
                    nav: row.nav
                    shell: row.shell
                    navId: row.navPrefix + "-" + index
                    navLayer: row.navLayer
                    navOrder: index
                    z: focused ? 1 : 0
                    text: String(modelData.label || modelData.title || modelData.id || "")
                    selected: String(modelData.id) === row.value
                    choice: !row.segmented
                    flat: row.flat && !row.segmented
                    segment: row.segmented
                    horizontalPadding: row.segmented ? 20 : 28
                    width: Math.max(row.segmented ? 92 : 0, implicitWidth)
                    height: row.optionHeight
                    reveal: function (node) {
                        const left = choices.start + node.x - 12;
                        const right = choices.start + node.x + node.width + 12;
                        let target = Math.min(row.offset, choices.limit);
                        if (left < target)
                            target = left;
                        else if (right > target + choiceViewport.width)
                            target = right - choiceViewport.width;
                        row.offset = Math.max(0, Math.min(choices.limit, target));
                        if (row.reveal)
                            row.reveal(row);
                    }
                    direction: row.keyHandler
                    onClicked: row.chosen(String(modelData.id))
                }
            }
        }
    }
    SpringValue {
        id: offsetMotion
        target: row.offset
        response: .38
        damping: 1
        animations: row.shell ? row.shell.animations : true
    }
}
