import QtQuick

Column {
    id: discussion
    property var app
    property var shell
    property var nav
    property string navLayer: ""
    property var comment: null
    property var reveal: null
    property bool loading: false
    property bool busy: false
    property string error: ""
    property var rows: []
    property string cursor: ""
    property bool more: false
    property int generation: 0
    spacing: 16
    function load(append) {
        const gen = ++generation;
        loading = true;
        error = "";
        const q = {
            series_id: app.playingItem.series_id,
            vid: app.currentVid
        };
        if (comment)
            q.comment_id = comment.comment_id;
        if (append)
            q.cursor = cursor;
        app.request(comment ? '/api/v1/replies' : '/api/v1/comments', q, null, (d, e) => {
            if (gen !== generation)
                return;
            loading = false;
            error = e;
            if (!e) {
                rows = (append ? rows : []).concat(d.items || []);
                cursor = d.next_cursor || "";
                more = d.has_more === true;
            }
        }, "GET", discussion);
    }
    function action(kind, row, text) {
        if (busy)
            return;
        busy = true;
        error = "";
        const b = {
            series_id: app.playingItem.series_id,
            vid: app.currentVid,
            action: kind
        };
        if (row)
            b.comment_id = row.comment_id;
        if (text)
            b.text = text;
        if (kind === "comment-like")
            b.value = !row.liked;
        app.request('/api/v1/player/action', {}, b, (d, e) => {
            busy = false;
            if (e)
                error = e;
            else
                load(false);
        }, "POST", discussion);
    }
    Component.onCompleted: load(false)
    UiText {
        visible: loading
        rawText: "正在加载…"
        font.pixelSize: 20
        color: "#b8b8bf"
    }
    UiText {
        visible: !!error
        width: parent.width
        rawText: error
        font.pixelSize: 16
        color: "#ffb5af"
        wrapMode: Text.Wrap
    }
    Rectangle {
        visible: discussion.comment !== null
        width: parent.width
        height: parentText.height + 36
        radius: 18
        color: "#0f0f0f"
        UiText {
            id: parentText
            x: 18
            y: 18
            width: parent.width - 36
            rawText: discussion.comment ? ((discussion.comment.author || "红果用户") + "\n" + (discussion.comment.text || "")) : ""
            font.pixelSize: 20
            lineHeightMode: Text.FixedHeight
            lineHeight: font.pixelSize * 1.5
            color: "#b8b8bf"
            wrapMode: Text.Wrap
        }
    }
    UiText {
        visible: !loading && !error && rows.length === 0
        rawText: "暂无评论\n欢迎分享你的看法。"
        font.pixelSize: 21
        color: "#b8b8bf"
    }
    Repeater {
        model: discussion.rows
        delegate: Rectangle {
            required property var modelData
            required property int index
            width: discussion.width
            height: content.height + 36
            radius: 18
            color: "#0f0f0f"
            Column {
                id: content
                x: 18
                y: 18
                width: parent.width - 36
                spacing: 14
                UiText {
                    rawText: modelData.author || modelData.nickname || "红果用户"
                    font.pixelSize: 16
                    color: "#b8b8bf"
                }
                UiText {
                    width: parent.width
                    rawText: modelData.text || ""
                    font.pixelSize: 20
                    lineHeightMode: Text.FixedHeight
                    lineHeight: font.pixelSize * 1.5
                    color: "#f1f1f3"
                    wrapMode: Text.Wrap
                }
                Flow {
                    visible: !modelData.read_only
                    width: parent.width
                    spacing: 12
                    Action {
                        nav: discussion.nav
                        shell: discussion.shell
                        navId: discussion.navLayer + "-comment-like-" + index
                        navLayer: discussion.navLayer
                        navOrder: index
                        flat: true
                        choice: true
                        text: "赞 " + (modelData.likes || 0)
                        selected: !!modelData.liked
                        enabled: !discussion.busy
                        reveal: discussion.reveal
                        onClicked: discussion.action("comment-like", modelData, "")
                    }
                    Action {
                        visible: discussion.comment === null
                        nav: discussion.nav
                        shell: discussion.shell
                        navId: discussion.navLayer + "-comment-reply-" + index
                        navLayer: discussion.navLayer
                        flat: true
                        text: "回复 " + (modelData.replies || 0)
                        reveal: discussion.reveal
                        onClicked: shell.openComments(modelData)
                    }
                    Action {
                        visible: modelData.own === true
                        nav: discussion.nav
                        shell: discussion.shell
                        navId: discussion.navLayer + "-comment-delete-" + index
                        navLayer: discussion.navLayer
                        flat: true
                        destructive: true
                        text: "删除"
                        enabled: !discussion.busy
                        reveal: discussion.reveal
                        onClicked: discussion.action("comment-delete", modelData, "")
                    }
                }
            }
        }
    }
    Action {
        visible: discussion.more
        nav: discussion.nav
        shell: discussion.shell
        navId: discussion.navLayer + "-more"
        navLayer: discussion.navLayer
        flat: true
        text: "加载更多"
        busy: discussion.loading
        reveal: discussion.reveal
        onClicked: discussion.load(true)
    }
    Row {
        spacing: 14
        Action {
            nav: discussion.nav
            shell: discussion.shell
            navId: discussion.navLayer + "-compose"
            navLayer: discussion.navLayer
            flat: true
            text: discussion.comment ? "回复" : "发表评论"
            enabled: !discussion.busy
            reveal: discussion.reveal
            onClicked: shell.input(discussion.comment ? "回复评论" : "发表评论", "", text => {
                if (text.trim())
                    discussion.action(discussion.comment ? "reply" : "comment", discussion.comment, text);
            }, false)
        }
        Action {
            nav: discussion.nav
            shell: discussion.shell
            navId: discussion.navLayer + "-refresh"
            navLayer: discussion.navLayer
            flat: true
            text: "刷新"
            enabled: !discussion.busy
            reveal: discussion.reveal
            onClicked: discussion.load(false)
        }
    }
}
