import QtQuick

// The logical viewport controls layout and scroll extent. Expand only its
// paint clip so centered focus scale, rims and soft shadows stay intact.
Item {
    id: viewport
    default property alias content: contentRoot.data
    property real horizontalBleed: 0
    property real verticalBleed: 36
    property bool containPaint: true

    Item {
        x: -viewport.horizontalBleed
        y: -viewport.verticalBleed
        width: viewport.width + 2 * viewport.horizontalBleed
        height: viewport.height + 2 * viewport.verticalBleed
        clip: viewport.containPaint
        Item {
            id: contentRoot
            x: viewport.horizontalBleed
            y: viewport.verticalBleed
            width: viewport.width
            height: viewport.height
        }
    }
}
