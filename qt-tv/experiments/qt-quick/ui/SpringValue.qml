import QtQuick
import "../HidSpring.js" as HidSpring

// Same formula and interruption semantics in the individual and shared drivers.
Item {
    id: motion
    visible: false
    property real target: 0
    property real value: target
    property real velocity: 0
    property real response: .38
    property real damping: 1
    property var exactProfile: null
    property bool animations: true
    property bool initialized: false
    property bool firstFramePending: false
    property double startedAt: 0
    property bool tracking: false
    readonly property var clock: runtime.springClock
    readonly property bool sharedDriver: clock !== null && clock.shared
    property var ownerClock: null
    property bool sharedActive: false
    property bool sharedFirst: false
    readonly property bool running: driver.running || sharedActive
    onTrackingChanged: { if (tracking) stop(); else retarget(); }
    onSharedDriverChanged: if (initialized && running) { stop(); retarget(); }
    function stop() {
        driver.running = false;
        sharedActive = false;
        if (ownerClock) ownerClock.remove(motion);
        ownerClock = null;
        firstFramePending = false;
    }
    function retarget() {
        if (!initialized || !animations || tracking) {
            value = target;
            velocity = 0;
            stop();
            return;
        }
        if (running) return;
        firstFramePending = runtime.probeEnabled && runtime.motionTrace;
        if (sharedDriver || firstFramePending) startedAt = runtime.animationTime();
        if (sharedDriver) {
            sharedFirst = true;
            sharedActive = true;
            ownerClock = clock;
            ownerClock.add(motion);
        } else driver.running = true;
    }
    function sharedStep(dt, now) {
        if (!sharedActive) return;
        // A new motion can join midway through the global frame. Its first step
        // covers only the time since that motion actually started.
        if (sharedFirst) dt = Math.max(0, now - startedAt);
        sharedFirst = false;
        advance(dt);
    }
    function advance(dt) {
        if (runtime.probeEnabled && runtime.motionTrace)
            runtime.noteMotionStep(dt, firstFramePending ? Math.max(0, runtime.animationTime() - startedAt) * 1000 : -1, firstFramePending && objectName !== "" ? objectName + ":" + target : "");
        firstFramePending = false;
        if (exactProfile) {
            const next = HidSpring.step(value, velocity, target, dt, exactProfile);
            const settled = Math.abs(target - next.x) < HidSpring.positionEpsilon
                && Math.abs(next.v) < HidSpring.velocityEpsilon;
            velocity = settled ? 0 : next.v;
            value = settled ? target : next.x;
            if (settled) stop();
            return;
        }
        const omega = 2 * Math.PI / Math.max(.05, motion.response), z = motion.damping;
        let x = motion.value - motion.target, v = motion.velocity;
        if (z >= .999) {
            const b = v + omega * x, e = Math.exp(-omega * dt);
            v = (v - omega * b * dt) * e;
            x = (x + b * dt) * e;
        } else {
            const a = z * omega, w = omega * Math.sqrt(1 - z * z), b = (v + a * x) / w, c = Math.cos(w * dt), s = Math.sin(w * dt), e = Math.exp(-a * dt);
            const nx = (x * c + b * s) * e;
            v = e * ((-a * x + w * b) * c + (-a * b - w * x) * s);
            x = nx;
        }
        motion.velocity = v;
        motion.value = motion.target + x;
        if (Math.abs(x) < .0005 && Math.abs(v) < .005) {
            motion.value = motion.target;
            motion.velocity = 0;
            stop();
        }
    }
    onTargetChanged: retarget()
    onAnimationsChanged: if (!animations) retarget()
    Component.onCompleted: { value = target; initialized = true; }
    Component.onDestruction: stop()
    FrameAnimation {
        id: driver
        running: false
        onTriggered: motion.advance(frameTime)
    }
}
