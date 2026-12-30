import QtQuick

// Touch follows the live spring position; release carries the finger velocity.
// Pointer handlers grab only after the drag threshold, leaving taps to buttons.
DragHandler {
    id: gesture
    target: null
    acceptedDevices: PointerDevice.TouchScreen
    property string axis: "y"
    property var motion
    property real value: 0
    property real maximum: 0
    property real extent: axis === "x" ? parent.width : parent.height
    property bool animations: true
    property real origin: 0
    property real shown: 0
    signal moved(real position)
    xAxis.enabled: axis === "x"
    yAxis.enabled: axis === "y"
    function bounded(x) { return Math.max(0, Math.min(maximum, x)); }
    onActiveChanged: {
        if (!motion) return;
        if (active) {
            origin = motion.value;
            shown = origin;
            motion.tracking = true;
        } else {
            const velocity = Math.max(-4000, Math.min(4000, -(axis === "x" ? centroid.velocity.x : centroid.velocity.y)));
            motion.value = shown;
            motion.velocity = animations ? velocity : 0;
            motion.tracking = false;
            const projected = animations ? shown + velocity * .499 : shown;
            moved(bounded(projected));
        }
    }
    onActiveTranslationChanged: {
        if (!active || !motion) return;
        const raw = origin - (axis === "x" ? activeTranslation.x : activeTranslation.y);
        const limit = bounded(raw), excess = raw - limit, length = Math.max(1, extent);
        shown = limit + Math.sign(excess) * length * .55 * Math.abs(excess) / (length + Math.abs(excess));
        moved(limit);
        motion.value = shown;
    }
}
