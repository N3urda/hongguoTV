import QtQuick
import "../InteractionTint.js" as Tint

Item {
    id: control
    property var sourceTexture2
    property real materialMix: 1
    property bool sampleReady: false
    property var sourceTexture
    required property Item sampleScene
    readonly property var materialCoordinates: materialShader.coordinates
    property bool frosted: true
    property bool panel: true
    // State patches inside a rail reuse that rail's material rather than
    // laying another glass, blur, or rim on top of it.
    property var underlay: null
    property vector2d stateLayers: Qt.vector2d(0, 0)
    // A state's antialiasing needs pixels outside its item rect even when
    // the shared glass beneath it is the only surface with rim and shadow.
    readonly property bool exteriorEffects: frosted && !underlay
    readonly property real effectPadding: exteriorEffects ? 28 : (frosted ? 3 : 0)
    property real sceneWidth: 1920
    property real sceneHeight: 1080
    property real cornerRadius: Math.min(width, height) / 2
    readonly property real resolvedRadius: Math.max(0, Math.min(cornerRadius, width / 2, height / 2))
    function sheenMapping(coordinates) {
        if (!underlay) return Qt.vector3d(0, 1, 0);
        const base = underlay.materialCoordinates;
        if (!base || !base.valid) return Qt.vector3d(0, 1, 0);
        const u = base.xAxis, v = base.yAxis;
        const det = u.x * v.y - u.y * v.x;
        if (Math.abs(det) < .001) return Qt.vector3d(0, 1, 0);
        function y(x, y) { return (u.x * y - u.y * x) / det; }
        return Qt.vector3d(y(coordinates.xAxis.x, coordinates.xAxis.y),
                           y(coordinates.yAxis.x, coordinates.yAxis.y),
                           y(coordinates.origin.x - base.origin.x, coordinates.origin.y - base.origin.y));
    }
    ShaderEffect {
        id: materialShader
        readonly property var coordinates: runtime.trackMaterialCoordinates(control, control.sampleScene, materialShader)
        Binding { target: materialShader.coordinates; property: "enabled"; value: control.frosted }
        anchors.fill: parent
        anchors.margins: -control.effectPadding
        property var source: control.sourceTexture
        property var source2: control.sourceTexture2
        property real blendAmount: control.materialMix
        property real sampleReady: control.sampleReady && coordinates.valid ? 1 : 0
        property vector2d elementSize: Qt.vector2d(control.width, control.height)
        property vector2d sampleOrigin: coordinates.origin
        property vector2d sampleXAxis: coordinates.xAxis
        property vector2d sampleYAxis: coordinates.yAxis
        property vector2d sceneSize: Qt.vector2d(control.sceneWidth, control.sceneHeight)
        property real radius: control.resolvedRadius
        property real materialMode: control.frosted ? 1 : 0
        property real panelWeight: (control.underlay ? control.underlay.panel : control.panel) ? 1 : 0
        property vector2d interactionLayers: control.stateLayers
        property vector3d sheenY: control.sheenMapping(coordinates)
        property real exteriorEffects: control.exteriorEffects ? 1 : 0
        property real dodgeGray: Tint.dodgeGray
        property real effectPadding: control.effectPadding
        vertexShader: "qrc:/shaders/surface.vert.qsb"
        fragmentShader: "qrc:/shaders/surface.frag.qsb"
    }
}
