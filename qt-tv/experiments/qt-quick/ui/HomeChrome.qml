import QtQuick

Item {
    id: homeChrome
    property var shell
    property var app
    property var nav
    property var view
    Row {
        x: shell.contentLeft
        y: homeChrome.view ? homeChrome.view.actionsY : 394
        opacity: 1 - shell.navigationProgress
        spacing: 18
        Action {
            nav: homeChrome.nav
            shell: homeChrome.shell
            navId: "home-mute"
            height: 66
            width: 146
            text: app.pref("muted", true) ? "静音" : "声音"
            icon: app.pref("muted", true) ? "volume-muted" : "volume"
            fontSize: 24
            onClicked: app.setPref("muted", !app.pref("muted", true))
            direction: function (key) {
                if (key === Qt.Key_Down) {
                    nav.set(homeChrome.view.entry());
                    return true;
                }
                if (key === Qt.Key_Up) {
                    nav.set("home-top-" + shell.homeTabIndex);
                    return true;
                }
                return false;
            }
        }
        Action {
            nav: homeChrome.nav
            shell: homeChrome.shell
            navId: "home-autoplay"
            height: 66
            width: app.pref("autoplay", true) ? 194 : 242
            text: app.pref("autoplay", true) ? "自动播放" : "自动播放已关"
            icon: app.pref("autoplay", true) ? "play" : "pause"
            selected: app.pref("autoplay", true)
            fontSize: 24
            onClicked: {
                app.setPref("autoplay", !app.pref("autoplay", true));
                shell.syncPlaying();
            }
            direction: function (key) {
                if (key === Qt.Key_Down) {
                    nav.set(homeChrome.view.entry());
                    return true;
                }
                if (key === Qt.Key_Up) {
                    nav.set("home-top-" + shell.homeTabIndex);
                    return true;
                }
                return false;
            }
        }
        Action {
            visible: app.mediaError !== ""
            nav: homeChrome.nav
            shell: homeChrome.shell
            navId: "home-preview-retry"
            height: 66
            text: "重试预览"
            icon: "retry"
            fontSize: 24
            onClicked: app.play(homeChrome.view.selected, 1, 0, true)
        }
    }
    // The top selector is one material group; its children never get separate glass.
    Surface {
        id: tabs
        x: (shell.compact ? shell.contentLeft : 192) + (shell.designWidth - (shell.compact ? shell.contentLeft : 192) - (shell.compact ? 20 : 40) - width * scale) / 2
        y: 24 - 180 * shell.navigationProgress
        opacity: 1 - shell.navigationProgress
        width: 629
        height: shell.compact ? 106 : 80
        scale: Math.min(1, (shell.designWidth - shell.contentLeft - 20) / 629)
        transformOrigin: Item.TopLeft
        cornerRadius: height / 2
        readonly property real inset: 7
        sceneWidth: shell.designWidth
        sceneHeight: shell.designHeight
        sourceTexture: shell.panelMaterialA
        sourceTexture2: shell.panelMaterialB
        materialMix: shell.materialWeight
        sampleReady: shell.materialReady
        sampleScene: shell.canvas
        frosted: shell.frosted
        Row {
            anchors.centerIn: parent
            spacing: 6
            Repeater {
                model: [
                    {
                        id: "45",
                        label: "关注"
                    },
                    {
                        id: "36",
                        label: "漫剧"
                    },
                    {
                        id: "39",
                        label: "真人剧"
                    },
                    {
                        id: "16",
                        label: "推荐"
                    },
                    {
                        id: "batch",
                        label: "换一批"
                    }
                ]
                delegate: Action {
                    required property var modelData
                    required property int index
                    nav: homeChrome.nav
                    shell: homeChrome.shell
                    navId: "home-top-" + index
                    navOrder: index
                    width: index === 2 || index === 4 ? 133.5 : 108
                    height: tabs.height - 2 * tabs.inset
                    radius: tabs.cornerRadius - tabs.inset
                    segment: true
                    blendSurface: tabs
                    fontSize: 25.5
                    text: app.batchBusy && index === 4 ? "加载中" : modelData.label
                    selected: app.channel === modelData.id
                    onFocusedByRemote: shell.homeTabIndex = index
                    onClicked: {
                        if (index === 4)
                            app.nextBatch();
                        else {
                            homeChrome.view.selectedIndex = 0;
                            app.channel = modelData.id;
                            app.load("home");
                        }
                    }
                    direction: function (key) {
                        if (key === Qt.Key_Down) {
                            nav.set("home-mute");
                            return true;
                        }
                        if (key === Qt.Key_Up)
                            return true;
                        return false;
                    }
                }
            }
        }
    }
}
