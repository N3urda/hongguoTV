import QtQuick

Item {
    id: control
    property var sourceTexture2
    property real materialMix: 1
    property var sourceTexture
    property real sampleX: 0
    property real sampleY: 0
    property bool frosted: true
    property string text: ""
    property bool highlighted: false
    property real cornerRadius: height / 2
    ShaderEffect {
        anchors.fill: parent
        property var source: control.sourceTexture
        property var source2: control.sourceTexture2
        property real blendAmount: control.materialMix
        property vector2d elementSize: Qt.vector2d(width, height)
        property vector2d sampleOffset: Qt.vector2d(control.sampleX, control.sampleY)
        property vector2d sceneSize: Qt.vector2d(1920, 1080)
        property real radius: control.cornerRadius
        property real materialMode: control.frosted ? 1 : 0
        fragmentShader: "qrc:/shaders/glass.frag.qsb"
    }
    Rectangle {
        anchors.fill: parent
        radius: parent.height / 2
        color: "#f5f5f5"
        visible: control.highlighted
    }
    Text {
        anchors.centerIn: parent
        text: control.text
        color: control.highlighted ? "#202020" : "#eeeeee"
        font.pixelSize: 26
        font.weight: Font.DemiBold
    }
}
