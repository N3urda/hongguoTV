import QtQuick

// Three downsample passes, two filtered upsample passes, then bilinear
// composition. All intermediates stay at or below half the input dimensions.
Item {
    id: blur
    required property var inputTexture
    property size inputSize: Qt.size(192, 108)
    property real spread: 1
    property bool smoothSampling: true
    width: Math.ceil(inputSize.width / 2)
    height: Math.ceil(inputSize.height / 2)
    layer.enabled: true
    layer.smooth: smoothSampling

    component Pass: ShaderEffect {
        required property Item input
        property bool upwards: false
        property size sampleSize: Qt.size(input.width, input.height)
        property var source: input
        property real upsample: upwards ? 1 : 0
        property vector2d texel: Qt.vector2d(.5 * blur.spread / Math.max(1, sampleSize.width),
                                            .5 * blur.spread / Math.max(1, sampleSize.height))
        layer.enabled: true
        layer.smooth: true
        visible: false
        fragmentShader: "qrc:/shaders/dual_kawase.frag.qsb"
    }

    Pass { id: d1; input: blur.inputTexture; sampleSize: blur.inputSize; width: blur.width; height: blur.height }
    Pass { id: d2; input: d1; width: Math.ceil(d1.width / 2); height: Math.ceil(d1.height / 2) }
    Pass { id: d3; input: d2; width: Math.ceil(d2.width / 2); height: Math.ceil(d2.height / 2) }
    Pass { id: u2; input: d3; upwards: true; width: d2.width; height: d2.height }
    Pass {
        input: u2
        upwards: true
        anchors.fill: parent
        visible: true
        // The enclosing item is the final texture; no extra copy layer here.
        layer.enabled: false
    }
}
