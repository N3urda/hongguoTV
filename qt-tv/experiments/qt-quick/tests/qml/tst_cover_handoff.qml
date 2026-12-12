import QtQuick
import QtTest
import "../../CoverHandoff.js" as Handoff

TestCase {
    name: "CoverHandoff"

    function test_dockBeforeTransfer() {
        for (let i = 0; i <= 1000; ++i) {
            const t = i / 1000, photo = Handoff.sourceOpacity(t), overlay = Handoff.overlayOpacity(t);
            if (photo > 0) compare(Handoff.geometry(t), 0);
            if (overlay < 1) compare(photo, 1);
        }
        compare(Handoff.overlayOpacity(0), 0);
        compare(Handoff.sourceOpacity(0), 1);
        compare(Handoff.geometry(1), 1);
        compare(Handoff.sourceOpacity(1), 0);
    }

    function test_geometryPreservesSpringVelocity() {
        const delta = .00001, slope = 1 / (1 - Handoff.docked);
        for (let i = 1; i < 1000; ++i) {
            const t = i / 1000;
            if (t > Handoff.docked)
                verify(Math.abs((Handoff.geometry(t + delta) - Handoff.geometry(t)) / delta - slope) < .000001);
        }
        verify(Handoff.docked < .01);
        compare(Handoff.geometry(Handoff.docked), 0);
    }
}
