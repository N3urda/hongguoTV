import QtQuick
import QtTest
import "../../ui"
import "../../HidSpring.js" as HidSpring

Item {
    width: 640; height: 360
    QtObject {
        id: runtime
        property var springClock: clock
        property bool probeEnabled: false
        property bool motionTrace: false
        function animationTime() { return Date.now() / 1000; }
    }
    SpringClock { id: clock; shared: true }
    Component { id: factory; SpringValue {} }
    Loader { id: victim; active: false; sourceComponent: factory }
    TestCase {
        name: "SharedSpringLifecycle"
        when: windowShown
        property var a
        property var b
        function init() {
            clock.shared = true;
            a = factory.createObject(parent, {target: 0});
            b = factory.createObject(parent, {target: 0});
        }
        function cleanup() {
            victim.active = false;
            if (a) { a.destroy(); a = null; }
            if (b) { b.destroy(); b = null; }
            wait(0);
            compare(clock.activeCount, 0);
            compare(clock.ticking, false);
        }
        function test_join_settle() {
            compare(clock.ticking, false);
            a.target = 1;
            tryVerify(() => a.value > 0 && a.value < 1);
            b.target = 1;
            compare(clock.activeCount, 2);
            tryVerify(() => !a.running && !b.running, 3000);
            compare(a.value, 1); compare(b.value, 1);
            compare(clock.ticking, false);
        }
        function test_join_uses_own_elapsed_time() {
            a.target = 1;
            a.startedAt = 10;
            a.sharedFirst = true;
            a.sharedStep(.2, 10.01);
            const omega = 2 * Math.PI / a.response;
            const expected = 1 - (1 + omega * .01) * Math.exp(-omega * .01);
            fuzzyCompare(a.value, expected, .000000001);
        }
        function test_reverse() {
            a.target = 1;
            tryVerify(() => a.value > .1 && a.value < .9);
            const value = a.value, velocity = a.velocity;
            a.target = 0;
            compare(a.value, value); compare(a.velocity, velocity);
            tryVerify(() => !a.running, 3000);
            compare(a.value, 0);
        }
        function test_hidSpringUsesSameResponseAndRealTimeInBothDirections() {
            const response = .6, dt = .09, omega = 2 * Math.PI / response;
            const profile = HidSpring.profile(response, 1);
            a.exactProfile = profile;
            a.target = 1;
            a.advance(dt);
            fuzzyCompare(a.value, 1 - (1 + omega * dt) * Math.exp(-omega * dt), 1e-10);
            const x = a.value, v = a.velocity;
            a.target = 0;
            compare(a.value, x);
            compare(a.velocity, v);
            a.advance(dt);
            fuzzyCompare(a.value, Math.exp(-omega * dt) * (x + (v + omega * x) * dt), 1e-10);
            fuzzyCompare(a.velocity, Math.exp(-omega * dt) * (v - omega * (v + omega * x) * dt), 1e-10);
            tryVerify(() => !a.running, 3000);
            compare(a.value, 0);
        }
        function test_hidSpringIsIndependentOfFramePartition() {
            const profile = HidSpring.profile(.6, 1);
            const one = HidSpring.step(1, 0, 0, .12, profile);
            let split = {x: 1, v: 0};
            for (const dt of [.015, .040, .065])
                split = HidSpring.step(split.x, split.v, 0, dt, profile);
            fuzzyCompare(one.x, split.x, 1e-10);
            fuzzyCompare(one.v, split.v, 1e-10);
        }
        function test_tracking_and_reduced_motion() {
            a.target = 1; b.target = 1;
            a.tracking = true;
            compare(a.running, false); compare(clock.activeCount, 1);
            a.value = .4; a.target = .6;
            compare(a.value, .6);
            a.tracking = false;
            a.target = 1;
            a.animations = false;
            compare(a.value, 1); compare(a.velocity, 0); compare(a.running, false);
            b.animations = false;
            compare(clock.ticking, false);
        }
        function test_destroy_during_another_step() {
            failOnWarning(/.*/);
            a.valueChanged.connect(() => { victim.active = false; });
            a.target = 1;
            victim.active = true;
            victim.item.target = 1;
            compare(clock.activeCount, 2);
            tryVerify(() => victim.item === null);
            compare(clock.activeCount, 1);
            tryVerify(() => !a.running, 3000);
        }
        function test_destroy_running() {
            a.target = 1; b.target = 1;
            a.destroy(); a = null;
            wait(0);
            compare(clock.activeCount, 1);
            tryVerify(() => !b.running, 3000);
        }
        function test_live_driver_switch() {
            a.target = 1;
            tryVerify(() => a.value > .1 && a.value < .9);
            const x = a.value, v = a.velocity;
            clock.shared = false;
            compare(a.value, x); compare(a.velocity, v);
            compare(clock.activeCount, 0);
            verify(a.running);
            clock.shared = true;
            compare(a.value, x); compare(a.velocity, v);
            compare(clock.activeCount, 1);
            tryVerify(() => !a.running, 3000);
            compare(a.value, 1);
        }
    }
}
