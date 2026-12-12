import QtQuick

ScrollPage {
    id: page
    required property var shell
    required property var app
    required property var nav
    readonly property var offline: runtime.offline
    readonly property var entries: offline.entries
    readonly property real usedBytes: entries.reduce((sum, row) => sum + row.offline_bytes, 0)
    topPadding: 52
    spacing: 20
    animations: shell.animations

    function size(bytes) {
        return (bytes / (1024 * 1024)).toFixed(1) + " MB";
    }
    function askRemove(row, index) {
        shell.confirm("删除已下载的剧集？", row.title + " · 第 " + row.offline_episode + " 集", () => {
            if (offline.remove(row.offline_key)) selectAfterRemoval(index);
            else app.toast("无法删除下载");
        }, "删除");
    }
    function selectAfterRemoval(index) {
        restoreFocus.target = entries.length ? "download-play-" + Math.min(index, entries.length - 1) :
            app.downloading ? "download-cancel" : "download-empty";
        restoreFocus.revision = nav.inputRevision;
        restoreFocus.restart();
    }
    Timer {
        id: restoreFocus
        interval: 70
        property string target
        property int revision
        onTriggered: if (app.section === "downloads" && nav.inputRevision === revision && !shell.modals.length)
            nav.set(target)
    }

    UiText {
        rawText: "离线下载"
        font.pixelSize: 58
        font.weight: Font.Bold
        color: "#f1f1f3"
    }
    UiText {
        rawText: page.entries.length ? page.entries.length + " 集 · " + page.size(page.usedBytes) + " / 2 GB" : "下载的剧集可以断网播放"
        font.pixelSize: 24
        color: "#b8b8bf"
    }
    Action {
        visible: app.downloading
        nav: page.nav
        shell: page.shell
        navId: "download-cancel"
        navOrder: 0
        text: "取消下载"
        status: offline.progress >= 0 ? Math.floor(offline.progress * 100) + "%" : "准备中"
        width: 210
        height: 72
        reveal: node => page.reveal(node)
        onClicked: app.cancelDownload()
    }
    Action {
        visible: !page.entries.length && !app.downloading
        nav: page.nav
        shell: page.shell
        navId: "download-empty"
        text: "去找剧"
        accessibleLabel: "暂无下载，去找剧"
        reveal: node => page.reveal(node)
        onClicked: shell.activateSection("browse", true)
    }
    UiText {
        visible: !page.entries.length && !app.downloading
        rawText: "在播放页打开「互动」，选择「下载本集」。"
        width: page.width
        wrapMode: Text.WordWrap
        font.pixelSize: 23
        color: "#b8b8bf"
    }
    Repeater {
        model: page.entries
        delegate: Row {
            id: entry
            required property var modelData
            required property int index
            spacing: 16
            width: page.width
            height: 108
            Action {
                nav: page.nav
                shell: page.shell
                navId: "download-play-" + entry.index
                navOrder: 10 + entry.index * 2
                cardRole: true
                flat: true
                radius: 28
                width: parent.width - removeButton.width - parent.spacing
                height: parent.height
                text: ""
                accessibleLabel: "播放" + entry.modelData.title + "第" + entry.modelData.offline_episode + "集"
                reveal: node => page.reveal(node)
                onClicked: shell.enterPlayback(entry.modelData, null, false)
                Column {
                    x: 25
                    width: parent.width - 50
                    anchors.verticalCenter: parent.verticalCenter
                    spacing: 7
                    UiText {
                        rawText: entry.modelData.title
                        width: parent.width
                        elide: Text.ElideRight
                        color: parent.parent.foreground
                        font.pixelSize: 27
                        font.weight: Font.DemiBold
                    }
                    UiText {
                        width: parent.width
                        elide: Text.ElideRight
                        rawText: "第 " + entry.modelData.offline_episode + " 集 · " +
                            page.size(entry.modelData.offline_bytes) +
                            (entry.modelData.offline_quality ? " · " + entry.modelData.offline_quality : "") +
                            (entry.modelData.offline_position > 0 ? " · 续播 " + shell.time(entry.modelData.offline_position) : "")
                        color: parent.parent.secondaryInk
                        font.pixelSize: 20
                    }
                }
            }
            Action {
                id: removeButton
                nav: page.nav
                shell: page.shell
                navId: "download-remove-" + entry.index
                navOrder: 11 + entry.index * 2
                flat: true
                destructive: true
                text: "删除"
                width: 108
                height: 62
                anchors.verticalCenter: parent.verticalCenter
                reveal: node => page.reveal(node)
                onClicked: page.askRemove(entry.modelData, entry.index)
            }
        }
    }
}
