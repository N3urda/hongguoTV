import QtQuick
import QtTest
import "../../PopupPlacement.js" as Placement

TestCase {
    name: "PopupPlacement"
    function test_desktop_preference_and_gap() {
        const a = {y: 850, height: 64};
        const p = Placement.vertical(1080, 620, a, 26);
        compare(p.height, 620);
        compare(a.y - p.y - p.height, 26);
        compare(p.edge, p.height);
    }
    function test_short_window_keeps_gap_by_shrinking_menu() {
        const p = Placement.vertical(432, 620, {y:230, height:64}, 22);
        compare(p.y, 16);
        compare(p.height, 192);
        compare(p.edge, 192);
    }
    function test_uses_lower_edge_if_top_cannot_fit() {
        const p = Placement.vertical(640, 248, {y:100, height:64}, 22);
        compare(p.y, 186);
        compare(p.height, 248);
        compare(p.edge, 0);
    }
    function test_centered_alert_geometry_unchanged() {
        const p = Placement.vertical(1080, 480, null, 26);
        compare(p.y, 300);
        compare(p.height, 480);
    }
}
