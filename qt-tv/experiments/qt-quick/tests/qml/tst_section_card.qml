import QtQuick
import QtTest
import "../../ui"

Item {
    width: 720
    height: 480
    QtObject {
        id: runtime
        property string locale: "zh-CN"
        function translate(raw, language) { return raw; }
    }
    SectionCard {
        id: card
        width: 600
        spacing: 8
        Item { implicitHeight: 22; width: 200 }
        Item { implicitHeight: 56; width: 200 }
    }
    SectionCard {
        id: headed
        width: 360
        title: "默认清晰度"
        description: "新片优先使用所选清晰度，片源没有该档位时按可用档播放。"
        Item { id: control; width: 100; height: headed.controlHeight }
    }
    TestCase {
        name: "SectionCard"
        when: windowShown
        function test_text_and_controls_use_distinct_rails() {
            compare(headed.textInset, headed.inset + 10);
            tryVerify(() => headed.bodyTop > headed.textTop + headed.controlGap);
            const p = control.mapToItem(headed, 0, 0);
            compare(p.x, headed.inset);
            compare(p.y, headed.bodyTop);
            compare(headed.height - p.y - control.height, headed.inset);
        }
        function test_corner_centers_and_intrinsic_height() {
            compare(card.radius - card.inset, card.controlRadius);
            compare(card.controlRadius, card.controlHeight / 2);
            tryCompare(card, "height", 22 + 56 + 8 + 2 * card.inset);
        }
    }
}
