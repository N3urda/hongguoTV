import QtQuick

SectionPage {
    id: page
    property var shell
    property var app
    property var nav
    pageTitle: "设置"
    animations: shell.animations
    function choices(values) {
        return values.map(x => ({id:x[0], label:x[1]}));
    }
    function group(key, title, subtitle, fallback, values) {
        return {key:key, title:title, subtitle:subtitle, fallback:fallback, options:choices(values)};
    }
    readonly property var toggleChoices: [[true,"开启"],[false,"关闭"]]
    readonly property var groups: [
        group("quality","默认清晰度","新片优先使用所选清晰度，片源没有该档位时按可用档播放。","",
            [["","自动"],["1080P","1080P"],["720P","720P"],["480P","480P"]]),
        group("defaultPlaybackSpeed","默认倍速","进入播放页时使用；不改变首页预览速度。",1,
            [[.75,"0.75×"],[1,"1×"],[1.25,"1.25×"],[1.5,"1.5×"],[2,"2×"]]),
        group("autoNext","自动连播","一集结束后自动播放下一集。",true,toggleChoices),
        group("seasonAutoplay","跨季自动连播","开启自动连播时，播完本季后继续下一季。",true,toggleChoices),
        group("decodeMode","解码方式","自动优先尝试硬件解码；更改后重新打开应用。","auto",
            [["auto","自动"],["software","软件解码"]]),
        group("autoplay","首页自动播放","选中卡片时自动播放预览。",true,toggleChoices),
        group("startupPage","启动页面","下次打开应用时进入所选页面。","home",
            [["home","推荐"],["browse","找剧"],["rank","排行榜"],["favorites","收藏"],["history","观看历史"]]),
        group("glassMode","界面材质","只影响控件，不改变首页模糊背景。",1,[[1,"毛玻璃"],[0,"实色"]]),
        group("animations","界面动画","关闭后，移动焦点和切换页面不播放动画。",true,toggleChoices),
        group("sidebarExpanded","侧栏标签","选择侧栏获得焦点时是否展开文字。",true,[[true,"自动展开"],[false,"仅图标"]]),
        group("portraitBlur","竖屏播放背景","为播放页的竖屏视频选择填充方式。",false,[[false,"黑色"],[true,"动态模糊"]])
    ]
    Repeater {
        model: page.groups
        delegate: SectionCard {
            id: settingGroup
            required property var modelData
            required property int index
            width: page.panelWidth
            title: modelData.title
            description: modelData.subtitle
            Flow {
                width: parent.width
                spacing: settingGroup.actionSpacing
                Repeater {
                    model: settingGroup.modelData.options
                    delegate: Action {
                        required property var modelData
                        required property int index
                        readonly property var group: settingGroup.modelData
                        nav: page.nav
                        shell: page.shell
                        navId: "settings-" + group.key + "-" + index
                        navOrder: settingGroup.index * 10 + index
                        flat: true
                        choice: true
                        height: settingGroup.controlHeight
                        radius: Math.min(width / 2, settingGroup.controlRadius)
                        text: modelData.label
                        selected: app.pref(group.key, group.fallback) === modelData.id
                        reveal: page.reveal
                        onClicked: {app.setPref(group.key, modelData.id);if(group.key==="decodeMode")app.toast("重新打开应用后生效");}
                    }
                }
            }
        }
    }
    SectionCard {
        id: licenseCard
        width: page.panelWidth
        title: "关于"
        description: "红果 TV Qt · " + runtime.version + "  ·  基于 N3urda/hongguoTV"
        Action {
            nav: page.nav
            shell: page.shell
            navId: "licenses"
            flat: true
            height: licenseCard.controlHeight
            radius: Math.min(width / 2, licenseCard.controlRadius)
            text: "第三方许可"
            reveal: page.reveal
            onClicked: shell.showLicenses()
        }
    }
}
