import QtQuick
import QtQuick.Effects

Item {
    id: card
    required property int index
    property bool active: true
    property bool optimizeLayers: true
    property real pixelRatio: 1
    readonly property size retainedTextureSize: Qt.size(Math.ceil(162 * pixelRatio), Math.ceil(162 / coverAspect * pixelRatio))
    property string title: ""
    property bool selected: false
    property bool masked: false
    property real coverAspect: .7
    property real lightX: .5
    property real emphasis: selected ? 1 : 0
    width: 162
    height: 300
    Behavior on emphasis {
        SpringAnimation {
            spring: 5
            damping: .5
            epsilon: .001
        }
    }
    Behavior on lightX {
        SpringAnimation {
            spring: 5
            damping: .5
            epsilon: .001
        }
    }
    Item {
        id: face
        visible: card.active
        width: 162
        height: 162 + (162 / card.coverAspect - 162) * card.emphasis
        anchors.bottom: parent.bottom
        scale: 1 + .1 * card.emphasis
        transformOrigin: Item.Bottom
        opacity: card.masked ? 0 : 1
        Rectangle {
            id: shadowShape
            anchors.fill: parent
            radius: 14
            color: "black"
            visible: false
            layer.enabled: true
            layer.textureSize: card.optimizeLayers ? card.retainedTextureSize : Qt.size(0, 0)
        }
        MultiEffect {
            anchors.fill: face
            source: shadowShape
            shadowEnabled: true
            shadowColor: "black"
            shadowOpacity: .26 * card.emphasis
            shadowBlur: .6
            shadowVerticalOffset: 8
            opacity: card.emphasis
        }
        Item {
            id: ink
            anchors.fill: parent
            layer.enabled: true
            layer.textureSize: card.optimizeLayers ? card.retainedTextureSize : Qt.size(0, 0)
            layer.effect: ShaderEffect {
                property var source
                property vector2d elementSize: Qt.vector2d(face.width, face.height)
                property real radius: 14
                property real intensity: card.emphasis
                property real lightX: card.lightX
                property real watchFraction: 0
                fragmentShader: "qrc:/shaders/card.frag.qsb"
            }
            Image {
                anchors.fill: parent
                source: "assets/cover-" + (card.index % 4) + ".jpg"
                fillMode: Image.PreserveAspectCrop
                sourceSize.width: 360
                asynchronous: true
            }
            Rectangle {
                anchors.fill: parent
                gradient: Gradient {
                    GradientStop {
                        position: .35
                        color: "transparent"
                    }
                    GradientStop {
                        position: 1
                        color: "#df000000"
                    }
                }
            }
            Column {
                x: 10
                width: parent.width - 20
                anchors.bottom: parent.bottom
                anchors.bottomMargin: 12
                spacing: 5
                Text {
                    width: parent.width
                    text: card.title
                    color: "#f1f1f3"
                    font.pixelSize: 14
                    font.weight: Font.DemiBold
                    wrapMode: Text.Wrap
                    maximumLineCount: 2
                    elide: Text.ElideRight
                }
                Text {
                    text: "全80集"
                    color: "#b8b8bf"
                    font.pixelSize: 11
                }
            }
        }
    }
}
