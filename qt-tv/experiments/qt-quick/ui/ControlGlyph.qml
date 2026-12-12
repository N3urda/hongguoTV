import QtQuick

Item {
    id: glyph
    property alias source: image.source
    property alias sourceSize: image.sourceSize
    property bool dark: false
    Image {
        id: image
        anchors.fill: parent
        visible: !glyph.dark
        fillMode: Image.PreserveAspectFit
    }
    // Reuse the SVG alpha with one texture lookup. No layer or extra render
    // pass, and user-supplied glyph shapes stay identical in both states.
    ShaderEffect {
        anchors.fill: image
        visible: glyph.dark && image.status === Image.Ready
        property var source: visible ? image : null
        fragmentShader: "qrc:/shaders/glyph_ink.frag.qsb"
    }
}
