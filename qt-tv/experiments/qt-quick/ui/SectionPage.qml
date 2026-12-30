import QtQuick

ScrollPage {
    id: page
    property string pageTitle: ""
    readonly property real panelWidth: Math.min(width, 1120)
    topPadding: 36
    bottomPadding: 64
    spacing: 18
    includeTopPaddingInScroll: true

    UiText {
        x: 28
        width: Math.max(0, page.panelWidth - 56)
        rawText: page.pageTitle
        font.pixelSize: 46
        font.weight: Font.Bold
        color: "#f1f1f3"
        wrapMode: Text.Wrap
    }
}
