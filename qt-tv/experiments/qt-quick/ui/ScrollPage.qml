import QtQuick

Item {
    id: viewport
    default property alias content: column.data
    property alias spacing: column.spacing
    property alias contentHeight: column.height
    property real offset: 0
    readonly property real renderedOffset: scrollMotion.value
    property real revealTopMargin: 40
    property bool animations: true
    property int topPadding: 40
    property int bottomPadding: 80
    property bool includeTopPaddingInScroll: false
    readonly property int scrollInset: includeTopPaddingInScroll ? topPadding : 0
    readonly property real scrollLimit: Math.max(0, column.height + scrollInset + bottomPadding - height)
    property alias body: column
    property real horizontalOverflow: 48
    property real topOverflow: 0
    property real bottomOverflow: 0
    clip: false
    function resetScroll() {
        offset = 0;
        if (scrollMotion && scrollMotion.initialized) {
            scrollMotion.stop();
            scrollMotion.value = 0;
            scrollMotion.velocity = 0;
        }
    }
    function reveal(node) {
        const p = node.mapToItem(column, 0, 0);
        const top = p.y + scrollInset - viewport.revealTopMargin, bottom = p.y + scrollInset + node.height + 40;
        let target = offset;
        if (top < offset)
            target = top;
        else if (bottom > offset + height)
            target = bottom - height;
        offset = Math.max(0, Math.min(scrollLimit, target));
    }
    SpringValue {
        id: scrollMotion
        target: viewport.offset
        response: .38
        damping: 1
        animations: viewport.animations
    }
    Item {
        x: -viewport.horizontalOverflow
        y: -viewport.topOverflow
        width: viewport.width + 2 * viewport.horizontalOverflow
        height: viewport.height + viewport.topOverflow + viewport.bottomOverflow
        clip: true
        Column {
            id: column
            x: viewport.horizontalOverflow
            y: viewport.topOverflow + viewport.topPadding - scrollMotion.value
            width: viewport.width
            spacing: 18
        }
    }
    TouchScroll {
        motion: scrollMotion
        value: viewport.offset
        maximum: viewport.scrollLimit
        animations: viewport.animations
        onMoved: position => viewport.offset = position
    }
    WheelHandler {
        onWheel: event => {
            viewport.offset = Math.max(0, Math.min(viewport.scrollLimit, viewport.offset - (event.pixelDelta.y || event.angleDelta.y)));
            event.accepted = true;
        }
    }
}
