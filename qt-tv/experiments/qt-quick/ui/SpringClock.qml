import QtQuick

// One window-owned ticker, running only while at least one spring needs steps.
Item {
    id: clock
    visible: false
    property bool shared: false
    property var motions: []
    property int activeCount: 0
    readonly property bool ticking: driver.running
    function add(motion) {
        if (motions.indexOf(motion) < 0) motions.push(motion);
        activeCount = motions.length;
        driver.running = activeCount > 0;
    }
    function remove(motion) {
        const index = motions.indexOf(motion);
        if (index >= 0) motions.splice(index, 1);
        activeCount = motions.length;
        driver.running = activeCount > 0;
    }
    FrameAnimation {
        id: driver
        running: false
        onTriggered: {
            const now = runtime.animationTime();
            // A step may settle, cancel or destroy another motion. Iterate a
            // snapshot and let each still-registered instance validate itself.
            const frame = clock.motions.slice();
            for (const motion of frame)
                if (motion && clock.motions.indexOf(motion) >= 0)
                    motion.sharedStep(frameTime, now);
        }
    }
}
