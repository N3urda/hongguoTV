import QtQuick
import QtQuick.Controls
import ".."

Item {
    id: chrome
    property var shell
    property var app
    property var nav
    readonly property var player: shell.player
    property real shown: visibilityMotion.value
    SpringValue {
        id: visibilityMotion
        target: chrome.shell.controlsVisible ? 1 : 0
        response: .38
        damping: 1
        animations: chrome.shell.animations
    }
    readonly property string lastControl: shell.lastPlayerControl
    readonly property bool playing: player.playbackState === 1
    readonly property var content: [
        {
            id: "previous",
            label: "上一集",
            icon: "previous",
            enabled: app.episode > 1 && !app.episodeLocked(app.episode - 1),
            width: 140
        },
        {
            id: "next",
            label: "下一集",
            icon: "next",
            enabled: app.episode < app.totalEpisodes && !app.episodeLocked(app.episode + 1),
            width: 140
        },
        {
            id: "episodes",
            label: "选集",
            status: app.totalEpisodes ? app.episode + " / " + app.totalEpisodes + " 集" : "第 " + app.episode + " 集",
            enabled: app.totalEpisodes > 0,
            width: 180
        }
    ].concat(app.seasons.length > 1 ? [
        {
            id: "seasons",
            label: "系列剧",
            enabled: true,
            width: 132
        }
    ] : [])
    readonly property string qualityLabel: {
        const preferred = app.pref("quality", "");
        const actual = app.playInfo.quality || "";
        if (!preferred) return actual && actual!=="自动" ? "自动 · "+actual : "自动";
        return actual && actual!==preferred ? preferred+" → "+actual : preferred;
    }
    readonly property var settings: [
        {
            id: "quality",
            label: "画质",
            status: chrome.qualityLabel,
            width: 174
        },
        {
            id: "speed",
            label: "速度",
            status: player.playbackRate + "×",
            width: 120
        },
        ...([
                {
                    id: "dialogueMix",
                    label: "人声增强",
                    status: shell.dialogueError ? "已恢复原声" : shell.dialogueMix === 0 ? "关闭" : shell.dialogueMix + "%",
                    width: 144
                }
            ]),
        {
            id: "favorite",
            label: "收藏",
            status: app.isFavorite(app.playingItem) ? "已收藏" : "未收藏",
            width: 100
        },
        {
            id: "interactions",
            label: "互动",
            width: 100
        },
        {
            id: "details",
            label: "详情",
            width: 100
        }
    ].filter(entry => !app.offlineKey || entry.id === "speed" || entry.id === "dialogueMix").concat(runtime.picoCinema && !app.offlineKey ? [{
            id: "picoCinema", label: "空间影院", enabled: shell.canOpenPicoCinema, width: 136
        }] : []).concat(runtime.desktop ? [
        {
            id: "fullscreen",
            label: shell.visibility === 5 ? "退出全屏" : "全屏",
            width: 116
        }
    ] : [])
    ListModel { id: contentKeys }
    ListModel { id: settingKeys }
    property bool buttonKeysReady: false
    function syncButtonKeys(keys, entries) {
        let prefix = 0;
        while (prefix < keys.count && prefix < entries.length && keys.get(prefix).buttonId === entries[prefix].id) ++prefix;
        if (prefix < keys.count) keys.remove(prefix, keys.count - prefix);
        for (let i = prefix; i < entries.length; ++i) keys.append({buttonId: entries[i].id});
    }
    onContentChanged: if (buttonKeysReady) syncButtonKeys(contentKeys, content)
    onSettingsChanged: if (buttonKeysReady) syncButtonKeys(settingKeys, settings)
    Component.onCompleted: {
        buttonKeysReady = true;
        syncButtonKeys(contentKeys, content);
        syncButtonKeys(settingKeys, settings);
    }
    visible: !shell.details && (shell.opened || shell.progress > .001)
    opacity: Math.max(0, Math.min(1, shown))
    property real dockOffset: 0
    property real scrubPosition: -1
    readonly property real displayedPosition: scrubPosition >= 0 ? scrubPosition : player.position
    readonly property bool interacting: scrub.active || dockTouch.active
    function revealControl(node) {
        const p = node.mapToItem(dockBody, 0, 0);
        const left = p.x - 20, right = p.x + node.width + 20;
        let target = dockOffset;
        if (left < target)
            target = left;
        else if (right > target + dockViewport.width)
            target = right - dockViewport.width;
        dockOffset = Math.max(0, Math.min(dockViewport.scrollLimit, target));
    }
    function rowKey(key) {
        if (key === Qt.Key_Up) {
            nav.set("player-center");
            return true;
        }
        if (key === Qt.Key_Down) {
            nav.set("player-track");
            return true;
        }
        return false;
    }
    Rectangle {
        anchors.bottom: parent.bottom
        width: parent.width
        height: 400
        opacity: shell.controlsProgress
        gradient: Gradient {
            GradientStop {
                position: 0
                color: "transparent"
            }
            GradientStop {
                position: .3
                color: "#52000000"
            }
            GradientStop {
                position: 1
                color: "#c7000000"
            }
        }
    }
    Action {
        id: center
        iconSize: 32
        focusIconScale: 1.2
        opacity: Math.max(0, Math.min(1, shell.progress))
        anchors.horizontalCenter: parent.horizontalCenter
        // In a short compact canvas the title and dock reach the midpoint.
        // Keep the single play/pause/loading target above that whole group.
        y: shell.compact ? Math.max(12, Math.min((parent.height - height) / 2, bottom.y - height - 16))
                         : (parent.height - height) / 2
        width: 104
        height: 104
        nav: chrome.nav
        shell: chrome.shell
        navId: "player-center"
        navLayer: "player"
        navOrder: 1
        accessibleLabel: shell.loadingPicture ? "正在加载" : app.mediaError ? "重试播放" : chrome.playing ? "暂停" : "播放"
        icon: shell.loadingPicture || shell.buffering ? "" : app.mediaError ? "retry" : chrome.playing ? "pause" : "play"
        onClicked: {
            if (app.mediaError)
                shell.showPlaybackError();
            else
                shell.togglePlayback();
        }
        direction: function (key) {
            if (key === Qt.Key_Left || key === Qt.Key_Right) {
                shell.seek(key === Qt.Key_Left ? -10 : 10);
                return true;
            }
            if (key === Qt.Key_Up) {
                nav.set("player-back");
                return true;
            }
            if (key === Qt.Key_Down) {
                if (!nav.set(shell.lastPlayerControl))
                    nav.set("player-episodes");
                return true;
            }
            return false;
        }
        BusyIndicator {
            anchors.centerIn: parent
            width: 52
            height: 52
            running: shell.loadingPicture || shell.buffering
            visible: running
        }
    }
    Column {
        id: bottom
        opacity: shell.controlsProgress
        x: 64
        y: shell.designHeight - height - 38 + (1 - shell.controlsProgress) * 200
        width: shell.designWidth - 128
        spacing: 18
        Column {
            spacing: 6
            UiText {
                rawText: "第" + app.episode + "集" + (app.totalEpisodes ? " · 全" + app.totalEpisodes + "集" : "")
                color: "#b8b8bf"
                font.pixelSize: 18
            }
            Row {
                width: bottom.width
                spacing: 16
                UiText {
                    rawText: app.playingItem.title || ""
                    color: "#f1f1f3"
                    font.pixelSize: 34
                    font.weight: Font.DemiBold
                    elide: Text.ElideRight
                    width: Math.min(implicitWidth, Math.max(0, parent.width - (score.visible ? score.implicitWidth + parent.spacing : 0)))
                }
                UiText {
                    id: score
                    visible: Number(app.score(app.playingItem)) > 0
                    rawText: "★ " + app.score(app.playingItem) + "分"
                    color: "#ffd28a"
                    font.pixelSize: 22
                    anchors.verticalCenter: parent.verticalCenter
                }
            }
        }
        FocusViewport {
            id: dockViewport
            readonly property real scrollLimit: Math.max(0, dockBody.width - width)
            horizontalBleed: shell.compact ? 24 : 0
            containPaint: shell.compact
            width: parent.width
            height: 80
            TouchScroll {
                id: dockTouch
                axis: "x"
                motion: dockMotion
                value: chrome.dockOffset
                maximum: dockViewport.scrollLimit
                animations: shell.animations
                onMoved: position => chrome.dockOffset = position
            }
            SpringValue {
                id: dockMotion
                target: chrome.dockOffset
                response: .38
                damping: 1
                animations: shell.animations
            }
            Item {
                id: dockBody
                x: -Math.min(dockViewport.scrollLimit, dockMotion.value)
                height: 80
                readonly property real inset: 8
                readonly property real radius: height / 2
                width: Math.max(dockViewport.width, contentRow.width + settingsRow.width + 56)
                Surface {
                    id: contentSurface
                    sceneWidth: shell.designWidth
                    sceneHeight: shell.designHeight
                    panel: false
                    width: contentRow.width + 2 * dockBody.inset
                    height: dockBody.height
                    cornerRadius: dockBody.radius
                    sourceTexture: shell.materialA
                    sourceTexture2: shell.materialB
                    materialMix: shell.materialWeight
                    sampleReady: shell.materialReady
                    sampleScene: shell.canvas
                    frosted: shell.frosted
                }
                Row {
                    id: contentRow
                    x: dockBody.inset
                    y: dockBody.inset
                    spacing: 4
                    Repeater {
                        model: shell.retainChromeButtons ? contentKeys : chrome.content
                        delegate: Action {
                            readonly property var entry: chrome.content[index] || {}
                            required property int index
                            property string buttonIdentity: entry.id || ""
                            // Keep the registered identity until destruction,
                            // including removal's transient out-of-range index.
                            Component.onCompleted: { buttonIdentity = entry.id; shell.chromeButtonsCreated++; }
                            Component.onDestruction: shell.chromeButtonsRemoved++
                            nav: chrome.nav
                            shell: chrome.shell
                            navId: "player-" + buttonIdentity
                            navLayer: "player"
                            navOrder: index + 2
                            width: entry.width || 0
                            height: dockBody.height - 2 * dockBody.inset
                            radius: Math.min(width / 2, dockBody.radius - dockBody.inset)
                            fontSize: 20
                            segment: true
                            blendSurface: contentSurface
                            text: entry.label || ""
                            status: entry.status || ""
                            icon: entry.icon || ""
                            enabled: entry.enabled === true
                            reveal: chrome.revealControl
                            direction: chrome.rowKey
                            onFocusedByRemote: shell.lastPlayerControl = navId
                            onClicked: {
                                if (entry.id === "previous")
                                    shell.playEpisode(app.episode - 1);
                                else if (entry.id === "next")
                                    shell.playEpisode(app.episode + 1);
                                else
                                    shell.playerMenu(entry.id, this);
                            }
                        }
                    }
                }
                Surface {
                    id: settingsSurface
                    sceneWidth: shell.designWidth
                    sceneHeight: shell.designHeight
                    panel: false
                    x: settingsRow.x - dockBody.inset
                    width: settingsRow.width + 2 * dockBody.inset
                    height: dockBody.height
                    cornerRadius: dockBody.radius
                    sourceTexture: shell.materialA
                    sourceTexture2: shell.materialB
                    materialMix: shell.materialWeight
                    sampleReady: shell.materialReady
                    sampleScene: shell.canvas
                    frosted: shell.frosted
                }
                Row {
                    id: settingsRow
                    anchors.right: parent.right
                    anchors.rightMargin: dockBody.inset
                    y: dockBody.inset
                    spacing: 4
                    Repeater {
                        model: shell.retainChromeButtons ? settingKeys : chrome.settings
                        delegate: Action {
                            readonly property var entry: chrome.settings[index] || {}
                            required property int index
                            property string buttonIdentity: entry.id || ""
                            // Keep the registered identity until destruction,
                            // including removal's transient out-of-range index.
                            Component.onCompleted: { buttonIdentity = entry.id; shell.chromeButtonsCreated++; }
                            Component.onDestruction: shell.chromeButtonsRemoved++
                            nav: chrome.nav
                            shell: chrome.shell
                            navId: "player-" + buttonIdentity
                            navLayer: "player"
                            navOrder: index + 10
                            width: entry.width || 0
                            height: dockBody.height - 2 * dockBody.inset
                            radius: Math.min(width / 2, dockBody.radius - dockBody.inset)
                            fontSize: 20
                            segment: true
                            blendSurface: settingsSurface
                            text: entry.label || ""
                            status: entry.status || ""
                            enabled: entry.enabled !== false
                            accessory: entry.id === "interactions" ? "up" : entry.id === "speed" || entry.id === "quality" || entry.id === "episodes" ? "down" : ""
                            reveal: chrome.revealControl
                            direction: chrome.rowKey
                            onFocusedByRemote: shell.lastPlayerControl = navId
                            onClicked: {
                                if (entry.id === "favorite")
                                    app.toggleLibrary("favorite", app.playingItem);
                                else if (entry.id === "details")
                                    shell.openDetails();
                                else if (entry.id === "picoCinema")
                                    shell.openPicoCinema();
                                else if (entry.id === "fullscreen")
                                    shell.visibility === 5 ? shell.showNormal() : shell.showFullScreen();
                                else if (entry.id === "interactions")
                                    shell.openInteractions(this);
                                else
                                    shell.playerMenu(entry.id, this);
                            }
                        }
                    }
                }
            }
        }
        Action {
            id: track
            nav: chrome.nav
            shell: chrome.shell
            navId: "player-track"
            accessibleLabel: "播放进度，" + shell.time(chrome.displayedPosition)
            navLayer: "player"
            navOrder: 30
            width: parent.width
            height: 74
            text: ""
            segment: true
            onClicked: shell.seek(0)
            TapHandler {
                acceptedDevices: PointerDevice.TouchScreen | (runtime.windowedInput ? PointerDevice.Mouse | PointerDevice.TouchPad : 0)
                onTapped: point => {
                    nav.set("player-track");
                    player.position = Math.max(0, Math.min(player.duration, point.position.x / track.width * player.duration));
                    shell.wakeControls();
                }
            }
            DragHandler {
                id: scrub
                target: null
                acceptedDevices: PointerDevice.TouchScreen | (runtime.windowedInput ? PointerDevice.Mouse | PointerDevice.TouchPad : 0)
                xAxis.enabled: true
                yAxis.enabled: false
                property real startPosition: 0
                onActiveChanged: {
                    if (active) {
                        nav.set("player-track");
                        const pressed = centroid.pressPosition.x;
                        const playhead = player.duration > 0 ? player.position / player.duration * track.width : 0;
                        startPosition = Math.abs(pressed-playhead)<28 ? player.position : pressed / track.width * player.duration;
                        chrome.scrubPosition = startPosition;
                    } else if (chrome.scrubPosition >= 0) {
                        player.position = chrome.scrubPosition;
                        chrome.scrubPosition = -1;
                    }
                    shell.wakeControls();
                }
                onActiveTranslationChanged: if (active) {
                    chrome.scrubPosition = Math.max(0, Math.min(player.duration, startPosition + activeTranslation.x / track.width * player.duration));
                }
            }
            direction: function (key) {
                if (key === Qt.Key_Left || key === Qt.Key_Right) {
                    shell.seek(key === Qt.Key_Left ? -10 : 10);
                    return true;
                }
                if (key === Qt.Key_Up) {
                    if (!nav.set(shell.lastPlayerControl))
                        nav.set("player-episodes");
                    return true;
                }
                return key === Qt.Key_Down;
            }
            Rectangle {
                x: 0
                y: 15
                width: parent.width
                height: track.focused ? 10 : 4
                radius: height / 2
                color: "#38ffffff"
                Rectangle {
                    width: parent.width * Math.min(1, chrome.displayedPosition / Math.max(1, player.duration))
                    height: parent.height
                    radius: Math.min(width, height) / 2
                    color: "#f1f1f1"
                }
                Rectangle {
                    x: parent.width * Math.min(1, chrome.displayedPosition / Math.max(1, player.duration)) - width / 2
                    y: (parent.height - height) / 2
                    width: track.focused ? 20 : 8
                    height: width
                    radius: width / 2
                    color: "white"
                }
            }
            UiText {
                y: 45
                rawText: shell.time(chrome.displayedPosition) + " / " + shell.time(player.duration)
                font.pixelSize: 18
                color: "#b8b8bf"
            }
            UiText {
                y: 45
                anchors.right: parent.right
                rawText: "-" + shell.time(Math.max(0, player.duration - player.position))
                font.pixelSize: 18
                color: "#b8b8bf"
            }
        }
    }
}
