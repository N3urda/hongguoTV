import QtQuick

ScrollPage {
    id: page
    property var shell
    property var app
    property var nav
    property var detail: shell.detailItem || app.playingItem
    readonly property bool currentShow: shell.opened && detail.series_id === app.playingItem.series_id
    readonly property var record: app.libraryEntry(detail)
    readonly property string playLabel: {
        if (currentShow) return "返回播放";
        if (!record.episode) return "播放";
        if (record.completed && count > 0 && record.episode >= count) return "重新播放";
        if (record.completed) return "播放第 " + (Number(record.episode)+1) + " 集";
        return "继续第 " + record.episode + " 集" + (record.position > 0 ? " · " + shell.time(record.position*1000) : "");
    }
    property string tab: "episodes"
    property string error: ""
    property var seasons: []
    readonly property real detailsInset: shell.compact ? 44 : 192
    readonly property int count: app.episodeCount(detail)
    animations: shell.animations
    topPadding: 0
    spacing: 0
    property int detailGeneration: 0
    function loadDetail(item) {
        const gen = ++detailGeneration;
        detail = item;
        resetScroll();
        error = "";
        seasons = [];
        function received(d, e) {
            if (gen !== detailGeneration) return;
            if (e || !d) page.error = e || "剧集详情暂不可用";
            else {
                const merged = Object.assign({}, page.detail, d);
                if (!(d.episodes || []).length && (item.episodes || []).length) merged.episodes=item.episodes;
                page.detail = merged;
            }
        }
        app.request('/api/v1/series/detail', app.detailQuery(item, false), null, (d, e) => {
            if (gen !== detailGeneration) return;
            if (e && String(item.content_type || "") !== "1003")
                app.request('/api/v1/series/detail', app.detailQuery(item, true), null, received, "GET", page);
            else received(d, e);
        }, "GET", page);
    }
    Component.onCompleted: loadDetail(detail)
    Item {
        width: page.width
        height: shell.compact ? 340 : 454
        Image {
            id: heroCover
            anchors.fill: parent
            opacity: page.shell.sourceCoverOpacity(heroCover)
            source: app.cover(page.detail)
            fillMode: Image.PreserveAspectCrop
            sourceSize.width: 1600
        }
        Rectangle {
            anchors.fill: parent
            color: "black"
            visible: app.playingItem.series_id === page.detail.series_id && shell.videoAlpha > .99
        }
        ShaderEffectSource {
            id: heroSource
            sourceItem: shell.videoOutput
            sourceRect: shell.videoOutput.contentRect
            width: 320
            height: 180
            textureSize: Qt.size(320, 180)
            visible: false
            live: app.playingItem.series_id === page.detail.series_id
        }
        ShaderEffect {
            anchors.fill: parent
            visible: app.playingItem.series_id === page.detail.series_id && shell.videoAlpha > .99
            property var source: heroSource
            property real reveal: 1
            property real portrait: 0
            property vector2d elementSize: Qt.vector2d(width, height)
            property real cornerRadius: 0
            property real nativeSampling: 1
            property real rightFeather: 1
            property real videoAspect: Math.max(1, shell.sourceVideoWidth) / Math.max(1, shell.sourceVideoHeight)
            fragmentShader: "qrc:/shaders/preview.frag.qsb"
        }
        Rectangle {
            anchors.fill: parent
            gradient: Gradient {
                GradientStop {
                    position: .45
                    color: "transparent"
                }
                GradientStop {
                    position: 1
                    color: "#e8101012"
                }
            }
        }
        Action {
            x: 56
            y: 32
            nav: page.nav
            shell: page.shell
            navId: "detail-back"
            navLayer: "detail"
            flat: true
            text: shell.opened ? "返回播放" : "返回"
            icon: "back"
            reveal: page.reveal
            onClicked: shell.closeDetails()
        }
    }
    Column {
        x: page.detailsInset
        width: Math.max(0, page.width - x - (shell.compact ? 44 : 80))
        spacing: 20
        topPadding: 34
        bottomPadding: 60
        UiText {
            width: parent.width
            rawText: page.detail.title || ""
            font.pixelSize: shell.compact ? 38 : 48
            font.weight: Font.Bold
            color: "#f1f1f3"
            wrapMode: Text.Wrap
        }
        UiText {
            rawText: "全" + page.count + "集" + (page.detail.score ? " · " + page.detail.score + "分" : "")
            font.pixelSize: 16
            color: "#b8b8bf"
        }
        Flow {
            width: parent.width
            spacing: 14
            Action {
                nav: page.nav
                shell: page.shell
                navId: "detail-play"
                navLayer: "detail"
                flat: true
                text: page.playLabel
                icon: "play"
                reveal: page.reveal
                onClicked: {
                    const item = page.detail;
                    if (shell.opened && item.series_id === app.playingItem.series_id) {
                        shell.closeDetails();

                    } else {
                        shell.playFromDetails(item, heroCover);
                    }
                }
            }
            Action {
                nav: page.nav
                shell: page.shell
                navId: "detail-favorite"
                navLayer: "detail"
                flat: true
                choice: true
                text: "收藏"
                selected: app.isFavorite(page.detail)
                reveal: page.reveal
                onClicked: app.toggleLibrary("favorite", page.detail)
            }
            Action {
                visible: !page.detail.ended
                nav: page.nav
                shell: page.shell
                navId: "detail-follow"
                navLayer: "detail"
                flat: true
                text: page.detail.following_update ? "取消追更" : "追更"
                reveal: page.reveal
                onClicked: app.follow(page.detail)
            }
        }
        UiText {
            width: parent.width
            rawText: page.detail.intro || "暂无剧情介绍"
            font.pixelSize: 20
            lineHeightMode: Text.FixedHeight
            lineHeight: font.pixelSize * 1.5
            color: "#b8b8bf"
            wrapMode: Text.Wrap
        }
        UiText {
            visible: page.error !== ""
            rawText: page.error
            font.pixelSize: 16
            color: "#ffb5af"
        }
        UiText {
            visible: (page.detail.actors || []).length > 0
            rawText: "演员"
            font.pixelSize: 21
            color: "#f1f1f3"
            font.weight: Font.DemiBold
        }
        Flow {
            width: parent.width
            spacing: 16
            Repeater {
                model: page.detail.actors || []
                delegate: Action {
                    required property var modelData
                    required property int index
                    nav: page.nav
                    shell: page.shell
                    navId: "actor-" + index
                    accessibleLabel: modelData.name || "演员"
                    navLayer: "detail"
                    flat: true
                    text: ""
                    height: 64
                    width: actorContents.width + 36
                    reveal: page.reveal
                    Row {
                        id: actorContents
                        anchors.centerIn: parent
                        spacing: 12
                        Item {
                            width: 44
                            height: 60
                            visible: !!modelData.avatar
                            layer.enabled: true
                            layer.effect: ShaderEffect {
                                property var source
                                property vector2d elementSize: Qt.vector2d(44, 60)
                                property real radius: 22
                                property real intensity: 0
                                property real lightX: .5
                                property real watchFraction: 0
                                fragmentShader: "qrc:/shaders/card.frag.qsb"
                            }
                            Image {
                                anchors.fill: parent
                                source: modelData.avatar || ""
                                sourceSize.width: 96
                                fillMode: Image.PreserveAspectCrop
                                asynchronous: true
                            }
                        }
                        UiText {
                            rawText: modelData.name || "演员"
                            anchors.verticalCenter: parent.verticalCenter
                            font.pixelSize: 20
                            color: parent.parent.foreground
                        }
                    }
                    onClicked: shell.showActor(modelData, item => {
                        page.tab = "episodes";
                        page.loadDetail(item);
                    }, page)
                }
            }
        }
        ChoiceRow {
            nav: page.nav
            shell: page.shell
            navLayer: "detail"
            navPrefix: "detail-tab"
            options: [
                {
                    id: "episodes",
                    label: "选集"
                },
                {
                    id: "seasons",
                    label: "系列剧"
                },
                {
                    id: "reviews",
                    label: "剧评"
                },
                {
                    id: "recommend",
                    label: "更多推荐"
                }
            ]
            value: page.tab
            reveal: page.reveal
            onChosen: value => {
                page.tab = value;
                if (value === "seasons")
                    app.request('/api/v1/series/seasons', {
                        series_id: page.detail.series_id
                    }, null, (d, e) => {
                        if (e)
                            page.error = e;
                        else
                            page.seasons = d.items || [];
                    }, "GET", page);
            }
        }
        ListModel { id: episodeOptions }
        OptionGrid {
            id: detailEpisodes
            visible: page.tab === "episodes"
            width: parent.width
            columns: Math.max(1, Math.floor(width/106))
            height: Math.min(contentHeight, 68*5)
            layerName: "detail"
            prefix: "detail-episode-"
            shell: page.shell
            nav: page.nav
            revealParent: page.reveal
            model: episodeOptions
            property bool ready: false
            readonly property var sourceDetail: page.detail
            readonly property int selectedEpisode: page.currentShow ? app.episode : Number(page.record.episode || 0)
            function refresh() {
                if (!ready) return;
                reset();
                episodeOptions.clear();
                for (let i=1;i<=page.count;++i)
                    episodeOptions.append({optionLabel:String(i),optionEnabled:!app.episodeLocked(i,page.detail),
                        optionSelected:i===selectedEpisode,optionBusy:false,optionDestructive:false});
            }
            Component.onCompleted: {ready=true;refresh();}
            onSourceDetailChanged: Qt.callLater(refresh)
            onSelectedEpisodeChanged: if (ready) Qt.callLater(refresh)
            onChosen: index => {
                if (page.currentShow) {
                    shell.closeDetails();
                    if (app.episode !== index+1) shell.playEpisode(index+1);
                } else shell.playFromDetails(page.detail, heroCover, index+1);
            }
        }
        UiText {
            visible: page.tab === "reviews"
            rawText: (page.detail.reviews || []).length ? "" : "暂无剧评"
            font.pixelSize: 21
            color: "#b8b8bf"
        }
        Repeater {
            model: page.tab === "reviews" ? (page.detail.reviews || []) : []
            delegate: UiText {
                required property var modelData
                width: parent.width
                rawText: (modelData.user || modelData.name || "") + "\n" + (modelData.text || modelData.content || "")
                wrapMode: Text.Wrap
                font.pixelSize: 20
                color: "#b8b8bf"
            }
        }
        Flow {
            visible: page.tab === "seasons"
            width: parent.width
            spacing: 14
            Repeater {
                model: page.tab === "seasons" ? page.seasons : []
                delegate: Action {
                    required property var modelData
                    required property int index
                    nav: page.nav
                    shell: page.shell
                    navId: "detail-season-" + index
                    navLayer: "detail"
                    flat: true
                    text: modelData.title || ("第" + (index + 1) + "季")
                    reveal: page.reveal
                    onClicked: {
                        if (modelData.playable === false)
                            shell.reserve(modelData);
                        else shell.playFromDetails(modelData, null);
                    }
                }
            }
        }
        UiText {
            visible: page.tab === "seasons" && page.seasons.length === 0
            rawText: "暂无其他系列剧"
            font.pixelSize: 21
            color: "#b8b8bf"
        }
        Flow {
            visible: page.tab === "recommend"
            width: parent.width
            spacing: 26
            Repeater {
                model: page.tab === "recommend" ? (page.detail.recommendations || page.detail.related || []) : []
                delegate: Poster {
                    required property var modelData
                    required property int index
                    item: modelData
                    nav: page.nav
                    shell: page.shell
                    navId: "detail-related-" + index
                    navLayer: "detail"
                    width: 224
                    reveal: page.reveal
                    onClicked: {
                        shell.playFromDetails(item, this);
                    }
                }
            }
        }
    }
}
