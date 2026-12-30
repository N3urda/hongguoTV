import QtQuick

Rectangle {
    id: box
    property var nav
    property var shell
    property var app
    property string navId: "search-input"
    property string navLayer: "page"
    property int navOrder: -10
    property bool navEnabled: true
    property var direction: null
    property var reveal: null
    property alias value: edit.text
    property bool suggestEnabled: true
    property string placeholder: "搜索短剧、演员"
    property string inputLabel: placeholder
    property bool digits: false
    property int maxLength: 100
    property bool editing: false
    property bool armed: false
    readonly property bool focused: nav.current === navId && nav.layer === navLayer
    signal focusedByRemote
    signal submitted(string text)
    function activate() {
        editing = true;
        edit.forceActiveFocus();
        Qt.inputMethod.show();
    }
    width: 720
    height: 64
    radius: 32
    color: "#151515"
    border.width: focused ? 2 : 1
    border.color: focused ? "#eeeeee" : "#404040"
    Image {
        x: 24
        y: 18
        width: 28
        height: 28
        source: "../assets/search.svg"
    }
    UiText {
        x: 66
        anchors.verticalCenter: parent.verticalCenter
        rawText: box.placeholder
        color: "#85858d"
        font.pixelSize: 20
        visible: edit.text === "" && !edit.inputMethodComposing
    }
    TextInput {
        id: edit
        Accessible.name: runtime.translate(box.inputLabel, runtime.locale)
        x: 66
        width: parent.width - 92
        height: parent.height
        verticalAlignment: TextInput.AlignVCenter
        inputMethodHints: box.digits ? Qt.ImhDigitsOnly : Qt.ImhNone
        maximumLength: box.maxLength
        validator: RegularExpressionValidator {
            regularExpression: box.digits ? /^[0-9]*$/ : /^[\s\S]*$/
        }
        color: "#f1f1f3"
        font.pixelSize: 20
        clip: true
        selectByMouse: true
        activeFocusOnPress: true
        onActiveFocusChanged: if (activeFocus) {
            box.nav.current = box.navId;
            box.nav.layer = box.navLayer;
        }
        onTextEdited: if (box.suggestEnabled)
            box.app.suggest(text)
        onAccepted: {
            Qt.inputMethod.hide();
            box.editing = false;
            box.submitted(text);
        }
        Keys.onPressed: event => {
            if (inputMethodComposing)
                return;
            if (box.editing && (event.key === Qt.Key_Back || event.key === Qt.Key_Escape)) {
                Qt.inputMethod.hide();
                box.editing = false;
                box.nav.set(box, true);
                event.accepted = true;
            } else if (event.key === Qt.Key_Down || event.key === Qt.Key_Up || event.key === Qt.Key_Back || event.key === Qt.Key_Escape) {
                Qt.inputMethod.hide();
                box.editing = false;
                box.nav.key(event);
                event.accepted = true;
            } else if (!box.editing) {
                box.nav.key(event);
                event.accepted = true;
            }
        }
    }
    TapHandler {
        onTapped: {
            box.nav.set(box, true);
            box.activate();
        }
    }
    Keys.onPressed: event => {
        box.nav.key(event);
        event.accepted = true;
    }
    Keys.onReleased: event => {
        if (!box.editing) {
            box.nav.release(event);
            event.accepted = true;
        }
    }
    Component.onCompleted: nav.register(box)
    Component.onDestruction: if (nav)
        nav.unregister(box)
}
