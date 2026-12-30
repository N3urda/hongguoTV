import QtQuick

Text {
    property string rawText: ""
    text: runtime.translate(rawText, runtime.locale)
    textFormat: Text.PlainText
}
