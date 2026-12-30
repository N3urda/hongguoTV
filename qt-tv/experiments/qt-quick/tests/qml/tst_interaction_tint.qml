import QtQuick
import QtTest
import "../../InteractionTint.js" as Tint

TestCase {
    name: "InteractionTint"
    function test_layer_opacity() {
        compare(Tint.layers(false, 0), [0, 0]);
        compare(Tint.layers(true, 0), [.36, .16]);
        compare(Tint.layers(false, 1), [0, 1]);
        compare(Tint.layers(true, 1), [0, 1]);
        fuzzyCompare(Tint.layers(true, .5)[0], .18, .00001);
        fuzzyCompare(Tint.layers(true, .5)[1], .58, .00001);
        compare(Tint.darkInk(0), false);
        compare(Tint.darkInk(1), true);
    }
    function test_color_dodge_then_lighten() {
        // Flat #1C1C1C ends at #454545 for selected, and pure white for either focus.
        compare(Math.round(255 * Tint.channel(28 / 255, ...Tint.layers(true, 0))), 69);
        compare(Tint.channel(28 / 255, ...Tint.layers(true, 1)), 1);
        compare(Tint.channel(0, ...Tint.layers(false, 1)), 1);
        fuzzyCompare(Tint.channel(.75, .36, .16), .8656, .00001);
        fuzzyCompare(Tint.channel(0, .36, .16), .16, .00001);
        compare(Tint.channel(1, .36, .16), 1);
    }
}
