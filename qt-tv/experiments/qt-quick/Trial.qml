import QtQuick
import QtQuick.Window
import QtQuick.Effects
import QtMultimedia
import "Catalog.js" as Catalog

Window {
    id: window
    width: 1280
    height: 720
    visible: true
    color: "black"
    title: "红果 TV · Qt 对照原型"
    // Baseline switches remain available in this isolated trial for same-binary A/B.
    property real visualProgress: -1
    readonly property real displayProgress: visualProgress >= 0 ? visualProgress : progress
    property bool optimizeVideo: true
    // Full native-size intermediates cost more than the original small target at
    // the start of a card morph. Keep that path until it demonstrates a gain.
    property bool nativeCardVideo: false
    readonly property bool nativeVideoSampling: optimizeVideo && (!fromCard || nativeCardVideo)
    property bool optimizeCards: true
    property bool cullCards: true
    property bool freezeVideo: false
    property int testSeek: 0
    property int videoGeometryChanges: 0
    readonly property real sourceVideoWidth: Math.max(1, video.videoSink.videoSize.width)
    readonly property real sourceVideoHeight: Math.max(1, video.videoSink.videoSize.height)
    readonly property real videoLayerWidth: videoLayer.width
    readonly property real videoLayerHeight: videoLayer.height
    // Do not switch paths at every spring overshoot near 1. Wait for settlement.
    readonly property bool transitionMoving: visualProgress < 0 && presentationSpring.running
    readonly property bool directVideo: optimizeVideo && (!(portrait || fromCard) || (displayProgress >= 1 && !transitionMoving))
    readonly property bool backgroundCaptureActive: backgroundEffect.visible
    readonly property int videoCompositePasses: directVideo ? 1 : 2
    readonly property real videoTextureWidth: directVideo ? 0 : nativeVideoSampling ? sourceVideoWidth : videoLayer.width * devicePixelRatio
    readonly property real videoTextureHeight: directVideo ? 0 : nativeVideoSampling ? sourceVideoHeight : videoLayer.height * devicePixelRatio
    readonly property int activeCardCount: {
        let count = 0;
        for (let i = 0; i < 24; ++i)
            if (cardVisible(i))
                ++count;
        return count;
    }
    function cardVisible(index) {
        const left = cards.x + index * 188;
        return !cullCards || (left > -240 && left < 2160 && cards.y < 1200);
    }
    onFreezeVideoChanged: freezeVideo ? player.pause() : player.play()
    onTestSeekChanged: player.position = testSeek
    property bool opened: false
    property bool expanded: false
    property bool frosted: true
    property bool portrait: false
    property bool fromCard: false
    property bool controlsVisible: true
    property int currentCard: 0
    property int focusRow: 3 // sidebar=0, top=1, actions=2, cards=3, playback=4
    property int focusIndex: 0
    property real progress: opened ? 1 : 0
    property int decodedFrames: 0
    readonly property int videoPosition: player.position
    readonly property int videoStatus: player.mediaStatus
    readonly property string videoError: player.errorString
    property real originX: 0
    property real originY: 0
    property real originW: 162
    property real originH: 243
    property real scrollX: Math.max(0, currentCard - 6) * 188
    property real direction: 0
    Behavior on progress {
        SpringAnimation {
            id: presentationSpring
            spring: 3
            damping: .5
            epsilon: .0001
        }
    }
    Behavior on scrollX {
        SpringAnimation {
            spring: 5
            damping: .5
            epsilon: .1
        }
    }
    onCurrentCardChanged: {
        direction = currentCard % 2 ? 1 : -1;
    }
    function enter(cardOrigin) {
        fromCard = cardOrigin;
        if (cardOrigin) {
            originX = 281 + currentCard * 188 - scrollX - 8.1;
            originH = 178.2 / Catalog.aspects[currentCard % 4];
            originY = 1030 - originH;
            originW = 178.2;
        }
        opened = true;
        controlsVisible = true;
        focusRow = 4;
        focusIndex = 0;
        expanded = false;
    }
    function key(key) {
        if (key === Qt.Key_Escape || key === Qt.Key_Back) {
            if (opened && controlsVisible) {
                controlsVisible = false;
                return;
            }
            if (opened) {
                opened = false;
                focusRow = 3;
                return;
            }
            focusRow = 0;
            expanded = true;
            return;
        }
        if (opened) {
            if (!controlsVisible) {
                controlsVisible = true;
                return;
            }
            if (key === Qt.Key_Left)
                focusIndex = Math.max(0, focusIndex - 1);
            if (key === Qt.Key_Right)
                focusIndex = Math.min(7, focusIndex + 1);
            if (key === Qt.Key_Return || key === Qt.Key_Enter || key === Qt.Key_Select) {
                if (focusIndex === 0)
                    player.playbackState === MediaPlayer.PlayingState ? player.pause() : player.play();
            }
            return;
        }
        if (key === Qt.Key_Return || key === Qt.Key_Enter || key === Qt.Key_Select) {
            if (focusRow === 0) {
                focusRow = 3;
                expanded = false;
            } else if (focusRow === 3)
                enter(fromCard);
            else if (focusRow === 2 && focusIndex === 0)
                audio.muted = !audio.muted;
            return;
        }
        if (key === Qt.Key_Up) {
            focusRow = Math.max(0, focusRow - 1);
            focusIndex = 0;
            expanded = focusRow === 0;
        } else if (key === Qt.Key_Down) {
            focusRow = Math.min(3, focusRow + 1);
            focusIndex = 0;
            expanded = false;
        } else if (key === Qt.Key_Left) {
            if (focusRow === 3 && currentCard > 0)
                currentCard--;
            else if (focusIndex > 0)
                focusIndex--;
            else {
                focusRow = 0;
                expanded = true;
            }
        } else if (key === Qt.Key_Right) {
            if (focusRow === 0) {
                focusRow = 3;
                expanded = false;
            } else if (focusRow === 3)
                currentCard = Math.min(23, currentCard + 1);
            else
                focusIndex = Math.min(focusRow === 1 ? 4 : 1, focusIndex + 1);
        }
    }
    Item {
        id: canvas
        width: 1920
        height: 1080
        scale: window.width / 1920
        transformOrigin: Item.TopLeft
        focus: true
        Keys.onPressed: event => {
            window.key(event.key);
            event.accepted = true;
        }
        Item {
            id: scene
            anchors.fill: parent
            Item {
                id: backgroundSource
                width: 192
                height: 108
                Image {
                    anchors.fill: parent
                    source: "assets/cover-" + (window.currentCard % 4) + ".jpg"
                    fillMode: Image.PreserveAspectCrop
                    asynchronous: true
                }
            }
            ShaderEffectSource {
                id: backgroundTexture
                sourceItem: backgroundSource
                hideSource: true
                visible: false
                live: backgroundEffect.visible
                width: 192
                height: 108
                textureSize: Qt.size(192, 108)
            }
            MultiEffect {
                id: backgroundEffect
                // A full opaque landscape canvas completely covers this background.
                // Keep it live for portrait margins and card-origin transitions.
                visible: window.displayProgress < 1 && (!window.optimizeVideo || window.portrait || window.fromCard)
                anchors.fill: parent
                source: backgroundTexture
                blurEnabled: true
                blurMax: 16
                blur: .8
                brightness: -.28
                autoPaddingEnabled: false
                opacity: 1 - window.displayProgress
            }
            MediaPlayer {
                id: player
                source: "http://127.0.0.1:54212/media/" + (window.portrait ? "portrait" : "landscape") + "-120s.mp4"
                videoOutput: video
                audioOutput: AudioOutput {
                    id: audio
                    muted: true
                }
                loops: MediaPlayer.Infinite
                onSourceChanged: play()
                Component.onCompleted: play()
                onErrorOccurred: (error, message) => console.warn("TRIAL_VIDEO_ERROR", message)
            }
            Connections {
                target: video.videoSink
                function onVideoFrameChanged() {
                    window.decodedFrames++;
                }
            }
            Item {
                id: present
                property real homeW: window.portrait ? 729 : 1920
                property real homeH: window.portrait ? 1296 : 1080
                property real startX: window.fromCard ? window.originX : 1920 - homeW
                property real startY: window.fromCard ? window.originY : (1080 - homeH) / 2
                property real startW: window.fromCard ? window.originW : homeW
                property real startH: window.fromCard ? window.originH : homeH
                x: startX * (1 - window.displayProgress)
                y: startY * (1 - window.displayProgress)
                width: startW + (1920 - startW) * window.displayProgress
                height: startH + (1080 - startH) * window.displayProgress
                Image {
                    anchors.fill: parent
                    source: "assets/cover-" + (window.currentCard % 4) + ".jpg"
                    fillMode: Image.PreserveAspectCrop
                    opacity: window.fromCard ? 1 - window.displayProgress : 0
                    visible: opacity > 0
                }
                Item {
                    id: videoLayer
                    // Sample once at native video resolution. The mask performs contain mapping.
                    width: window.nativeVideoSampling && !window.directVideo ? window.sourceVideoWidth : present.width
                    height: window.nativeVideoSampling && !window.directVideo ? window.sourceVideoHeight : present.height
                    onWidthChanged: window.videoGeometryChanges++
                    onHeightChanged: window.videoGeometryChanges++
                    layer.textureSize: window.nativeVideoSampling && !window.directVideo ? Qt.size(width, height) : Qt.size(0, 0)
                    visible: window.directVideo
                    layer.enabled: !window.directVideo
                    Rectangle {
                        anchors.fill: parent
                        color: "black"
                    }
                    VideoOutput {
                        id: video
                        anchors.fill: parent
                        fillMode: VideoOutput.PreserveAspectFit
                    }
                }
                ShaderEffect {
                    anchors.fill: parent
                    visible: !window.directVideo
                    opacity: window.fromCard ? window.displayProgress : 1
                    property var source: window.directVideo ? null : videoLayer
                    property real reveal: window.displayProgress
                    property real nativeSampling: window.nativeVideoSampling ? 1 : 0
                    property real rightFeather: 1
                    property real videoAspect: window.sourceVideoWidth / window.sourceVideoHeight
                    property real portrait: window.portrait ? 1 : 0
                    property vector2d elementSize: Qt.vector2d(width, height)
                    property real cornerRadius: window.fromCard ? 14 * (1 - window.displayProgress) : 0
                    fragmentShader: "qrc:/shaders/preview.frag.qsb"
                }
            }
            // Contrast scrim fades with chrome, never over the player controls.
            Rectangle {
                anchors.fill: parent
                opacity: 1 - window.displayProgress
                gradient: Gradient {
                    orientation: Gradient.Horizontal
                    GradientStop {
                        position: 0
                        color: "#99000000"
                    }
                    GradientStop {
                        position: .55
                        color: "#33000000"
                    }
                    GradientStop {
                        position: 1
                        color: "transparent"
                    }
                }
            }
            Item {
                id: cards
                x: 281 - window.scrollX
                y: window.opened ? 1140 : 730
                width: 4500
                height: 300
                Behavior on y {
                    SpringAnimation {
                        spring: 3
                        damping: .5
                        epsilon: .05
                    }
                }
                Row {
                    spacing: 26
                    Repeater {
                        model: 24
                        delegate: Cover {
                            active: window.cardVisible(index)
                            optimizeLayers: window.optimizeCards
                            pixelRatio: window.devicePixelRatio
                            coverAspect: Catalog.aspects[index % 4]
                            title: Catalog.titles[index % Catalog.titles.length]
                            selected: index === window.currentCard && window.focusRow === 3
                            masked: window.fromCard && index === window.currentCard && window.displayProgress > .001
                            lightX: selected ? .5 : (.5 + .35 * window.direction)
                        }
                    }
                }
            }
        }
        // Double-buffered reduced-resolution material sampling; retained across transitions.
        ShaderEffectSource {
            id: sampleA
            sourceItem: scene
            width: 192
            height: 108
            textureSize: Qt.size(192, 108)
            visible: false
            live: false
        }
        ShaderEffectSource {
            id: sampleB
            sourceItem: scene
            width: 192
            height: 108
            textureSize: Qt.size(192, 108)
            visible: false
            live: false
        }
        property bool captureA: true
        property real blend: 1
        readonly property real weight: captureA ? blend : 1 - blend
        MultiEffect {
            id: controlA
            source: sampleA
            width: 192
            height: 108
            visible: false
            layer.enabled: true
            blurEnabled: true
            blurMax: 8
            blur: .18
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: controlB
            source: sampleB
            width: 192
            height: 108
            visible: false
            layer.enabled: true
            blurEnabled: true
            blurMax: 8
            blur: .18
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: panelA
            source: sampleA
            width: 192
            height: 108
            visible: false
            layer.enabled: true
            blurEnabled: true
            blurMax: 8
            blur: .28
            autoPaddingEnabled: false
        }
        MultiEffect {
            id: panelB
            source: sampleB
            width: 192
            height: 108
            visible: false
            layer.enabled: true
            blurEnabled: true
            blurMax: 8
            blur: .28
            autoPaddingEnabled: false
        }
        NumberAnimation {
            id: blendAnim
            target: canvas
            property: "blend"
            from: 0
            to: 1
            duration: 100
        }
        Timer {
            interval: 150
            repeat: true
            running: window.frosted
            triggeredOnStart: true
            onTriggered: {
                canvas.captureA = !canvas.captureA;
                if (canvas.captureA)
                    sampleA.scheduleUpdate();
                else
                    sampleB.scheduleUpdate();
                blendAnim.restart();
            }
        }
        GlassControl {
            id: tabs
            x: 645
            y: -140 + (164) * (1 - window.displayProgress)
            width: 630
            height: 80
            sourceTexture: panelA
            sourceTexture2: panelB
            materialMix: canvas.weight
            sampleX: x
            sampleY: y
            frosted: window.frosted
            Row {
                anchors.centerIn: parent
                spacing: 4
                Repeater {
                    model: ["关注", "漫剧", "真人剧", "推荐", "换一批"]
                    delegate: Rectangle {
                        required property string modelData
                        required property int index
                        width: 120
                        height: 68
                        radius: 34
                        color: window.focusRow === 1 && index === window.focusIndex ? "#f2f2f2" : index === 3 ? "#30ffffff" : "transparent"
                        Text {
                            anchors.centerIn: parent
                            text: modelData
                            font.pixelSize: 26
                            font.weight: Font.DemiBold
                            color: window.focusRow === 1 && index === window.focusIndex ? "#202024" : "#f1f1f3"
                        }
                    }
                }
            }
        }
        Column {
            x: 256
            y: 180
            spacing: 18
            opacity: 1 - window.displayProgress
            Text {
                text: "第1集 · 全80集"
                color: "#b8b8bf"
                font.pixelSize: 16
            }
            Text {
                width: 1150
                text: Catalog.titles[window.currentCard % Catalog.titles.length]
                color: "#f1f1f3"
                font.pixelSize: 48
                font.weight: Font.Bold
                maximumLineCount: 2
                wrapMode: Text.Wrap
            }
            Text {
                width: 1050
                maximumLineCount: 2
                wrapMode: Text.Wrap
                elide: Text.ElideRight
                text: Catalog.intros[window.currentCard % Catalog.intros.length]
                color: "#b8b8bf"
                font.pixelSize: 18
            }
        }
        Row {
            id: homeActions
            x: 256
            y: 394
            spacing: 18
            opacity: 1 - window.displayProgress
            Repeater {
                model: ["静音", "自动播放"]
                delegate: GlassControl {
                    required property int index
                    required property string modelData
                    width: index === 0 ? 146 : 194
                    height: 66
                    text: modelData
                    highlighted: window.focusRow === 2 && window.focusIndex === index
                    sourceTexture: controlA
                    sourceTexture2: controlB
                    materialMix: canvas.weight
                    sampleX: homeActions.x + x
                    sampleY: homeActions.y
                    frosted: window.frosted
                }
            }
        }
        // Sidebar last among home elements so expanded navigation stays above actions.
        GlassControl {
            id: sidebar
            x: 48 - 470 * window.displayProgress
            y: 60
            width: window.expanded ? 312 : 102
            height: 960
            cornerRadius: 51
            sourceTexture: panelA
            sourceTexture2: panelB
            materialMix: canvas.weight
            sampleX: x
            sampleY: y
            frosted: window.frosted
            Behavior on width {
                SpringAnimation {
                    spring: 3
                    damping: .5
                    epsilon: .05
                }
            }
            Column {
                x: 12
                y: 16
                spacing: 12
                Repeater {
                    model: ["▶", "推荐", "找剧", "排行", "新剧", "历史", "收藏", "追更", "打赏", "我的", "设置"]
                    delegate: Rectangle {
                        required property string modelData
                        required property int index
                        width: sidebar.width - 24
                        height: 72
                        radius: 36
                        color: index === 0 && window.focusRow === 0 ? "#f2f2f2" : index === 1 ? "#28ffffff" : "transparent"
                        Image {
                            x: 24
                            y: 21
                            width: 30
                            height: 30
                            visible: !window.expanded
                            source: "assets/" + ["play", "recommend", "search", "rank", "new", "history", "favorite", "bell", "heart", "user", "settings"][index] + ".svg"
                        }
                        Text {
                            anchors.centerIn: parent
                            visible: window.expanded
                            text: modelData
                            font.pixelSize: 26
                            color: "#f1f1f3"
                        }
                    }
                }
            }
        }
        Item {
            id: playControls
            x: 96
            y: 1100 - 300 * window.displayProgress
            opacity: window.controlsVisible ? window.displayProgress : 0
            visible: opacity > 0
            width: 1728
            height: 260
            Text {
                text: Catalog.titles[window.currentCard % Catalog.titles.length] + "   8.6"
                font.pixelSize: 32
                font.weight: Font.DemiBold
                color: "white"
            }
            Row {
                id: toolRow
                y: 65
                spacing: 14
                Repeater {
                    model: ["选集 · 1 / 80", "上一集", "下一集", "清晰度 · 1080P", "速度 · 1x", "收藏", "互动", "详情"]
                    delegate: GlassControl {
                        required property string modelData
                        required property int index
                        width: index === 3 ? 240 : index === 0 ? 220 : 165
                        height: 64
                        text: modelData
                        highlighted: window.focusRow === 4 && window.focusIndex === index
                        sourceTexture: controlA
                        sourceTexture2: controlB
                        materialMix: canvas.weight
                        sampleX: playControls.x + x
                        sampleY: playControls.y + toolRow.y
                        frosted: window.frosted
                    }
                }
            }
            Rectangle {
                x: 0
                y: 160
                width: 1728
                height: 8
                radius: 4
                color: "#55ffffff"
                Rectangle {
                    width: parent.width * (player.position % 120000) / 120000
                    height: 8
                    radius: 4
                    color: "white"
                }
            }
            Text {
                y: 192
                text: Math.floor(player.position / 60000) + ":" + ("0" + Math.floor(player.position / 1000) % 60).slice(-2) + " / 2:00"
                font.pixelSize: 22
                color: "white"
            }
        }
    }
}
