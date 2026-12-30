import QtQuick

// Visual gutters by role. Only the control rail participates in the
// concentric radius; the title rail gets optical clearance at the corner.
Rectangle {
    id: section
    default property alias content: column.data
    property alias spacing: column.spacing
    property string title: ""
    property string description: ""
    readonly property real inset: 18
    readonly property real textInset: 28
    readonly property real textOffset: textInset - inset
    readonly property real textTop: 24
    readonly property real headingGap: 6
    readonly property real controlGap: 16
    readonly property real actionSpacing: 12
    readonly property real controlHeight: 56
    readonly property real controlRadius: controlHeight / 2
    readonly property real bodyTop: header.visible ? header.y + header.implicitHeight
        + (column.implicitHeight > 0 ? controlGap : 0) : inset
    radius: inset + controlRadius
    height: bodyTop + column.implicitHeight + inset
    color: "#0f0f0f"

    Column {
        id: header
        x: section.textInset
        y: section.textTop
        width: Math.max(0, section.width - 2 * section.textInset)
        visible: section.title !== "" || section.description !== ""
        spacing: section.headingGap
        UiText {
            visible: rawText !== ""
            width: parent.width
            rawText: section.title
            font.pixelSize: 22
            font.weight: Font.DemiBold
            color: "#f1f1f3"
            wrapMode: Text.Wrap
        }
        UiText {
            visible: rawText !== ""
            width: Math.min(parent.width, 760)
            rawText: section.description
            font.pixelSize: 16
            lineHeight: 1.4
            color: "#b8b8bf"
            wrapMode: Text.Wrap
        }
    }
    Column {
        id: column
        x: section.inset
        y: section.bodyTop
        width: Math.max(0, section.width - 2 * section.inset)
        spacing: section.controlGap
    }
}
