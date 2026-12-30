import QtQuick

Item {
    id: overlay
    property var shell
    property var app
    property var rows: []
    property int end: 0
    property bool fetching: false
    property int generation: 0
    property string identity: app.playingItem.series_id + ":" + app.currentVid
    property real now: shell.player.position
    readonly property int lanes: Math.max(1, Math.min(12, Math.floor(height * (app.pref("danmakuRegion", "current") === "quarter" ? .25 : app.pref("danmakuRegion", "current") === "half" ? .5 : .7) / 40)))
    clip: true
    onIdentityChanged: {
        generation++;
        rows = [];
        end = 0;
        fetching = false;
        load();
    }
    FontMetrics {
        id: metrics
        font.pixelSize: 24
        font.weight: Font.Medium
    }
    function load() {
        if (fetching || !app.currentVid || !visible || !shell.player.duration)
            return;
        fetching = true;
        const gen = generation, start = Math.floor(shell.player.position / 300000) * 300000;
        app.request('/api/v1/danmaku', {
            series_id: app.playingItem.series_id,
            vid: app.currentVid,
            start: start,
            duration: shell.player.duration
        }, null, (d, e) => {
            if (gen !== generation)
                return;
            fetching = false;
            end = d.window_end || start + 300000;
            if (!e) {
                const ready = Array(overlay.lanes).fill(0), speed = (overlay.width + 1000) / 9000, lines = [];
                for (const row of (d.items || []).filter(x => x.text).sort((a, b) => (a.offset_ms || 0) - (b.offset_ms || 0))) {
                    const lane = ready.findIndex(t => t <= (row.offset_ms || 0));
                    if (lane < 0)
                        continue;
                    ready[lane] = (row.offset_ms || 0) + (metrics.advanceWidth(row.text) + 50) / speed;
                    lines.push(Object.assign({}, row, {
                        lane: lane
                    }));
                }
                rows = lines;
            }
        }, "GET", overlay);
    }
    onVisibleChanged: if (visible)
        load()
    Timer {
        interval: 500
        repeat: true
        running: overlay.visible
        onTriggered: if (overlay.end === 0 || overlay.now > overlay.end - 15000 || overlay.now < overlay.end - 330000)
            overlay.load()
    }
    FrameAnimation {
        running: overlay.visible && shell.player.playbackState === 1
        property real lastPosition: 0
        property real age: 0
        onTriggered: {
            const position = shell.player.position;
            if (position !== lastPosition) {
                lastPosition = position;
                age = 0;
            } else
                age = Math.min(350, age + frameTime * 1000);
            overlay.now = position + age;
        }
    }
    Repeater {
        model: overlay.rows
        delegate: Text {
            required property var modelData
            required property int index
            readonly property real age: overlay.now - (modelData.offset_ms || 0)
            visible: age >= 0 && age <= 14000 && x + width >= 0
            x: overlay.width - age * (overlay.width + 1000) / 9000
            y: 20 + (modelData.lane || 0) * 40
            text: modelData.text || ""
            font.pixelSize: 24
            font.weight: Font.Medium
            color: "white"
            style: Text.Outline
            styleColor: "#aa000000"
        }
    }
}
