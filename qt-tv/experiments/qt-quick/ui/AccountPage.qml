import QtQuick

SectionPage {
    id: page
    property var shell
    property var app
    property var nav
    property string phone: ""
    property string country: "+86"
    property string code: ""
    readonly property bool logged: app.account.logged_in === true
    readonly property var qr: app.account.qr_login || {}
    readonly property var profile: app.account.profile || {}
    readonly property bool phoneValid: /^\d{5,20}$/.test(phone)
    pageTitle: "我的"
    animations: shell.animations
    UiText {
        visible: app.accountError !== ""
        rawText: app.accountError
        x: 28
        width: page.panelWidth - 56
        wrapMode: Text.Wrap
        color: "#ffb5af"
        font.pixelSize: 20
    }
    SectionCard {
        id: accountCard
        width: page.panelWidth
        title: page.logged ? "已登录" : "登录红果账号"
        Column {
            visible: page.logged
            width: parent.width
            spacing: accountCard.actionSpacing
            UiText {
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: page.profile.name || page.profile.nickname || "红果用户"
                color: "#f1f1f3"
                font.pixelSize: 48
            }
            UiText {
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: app.account.phone || page.profile.phone || ""
                color: "#b8b8bf"
                font.pixelSize: 16
            }
            Action {
                nav: page.nav
                shell: page.shell
                navId: "account-logout"
                flat: true
                height: accountCard.controlHeight
                radius: Math.min(width / 2, accountCard.controlRadius)
                destructive: true
                text: "退出账号"
                reveal: page.reveal
                onClicked: shell.confirm("退出账号？", "本机记录将继续保留。", () => app.accountAction("logout"), "退出账号")
            }
        }
        Column {
            visible: !page.logged && app.account.phase === "mfa"
            width: parent.width
            spacing: accountCard.actionSpacing
            UiText {
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: "还需要短信验证"
                color: "#f1f1f3"
                font.pixelSize: 20
            }
            UiText {
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: "收件号码：" + (app.account.sms_number || "") + "\n短信内容：" + (app.account.sms_content || "")
                color: "#f1f1f3"
                font.pixelSize: 20
            }
            Image {
                visible: !!app.account.sms_qr
                source: app.account.sms_qr || ""
                width: 240
                height: 240
                fillMode: Image.PreserveAspectFit
            }
            UiText {
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: "先发送短信，再点击“我已发送”。"
                color: "#b8b8bf"
                font.pixelSize: 16
            }
            Flow {
                width: parent.width
                spacing: accountCard.actionSpacing
                Action {
                    nav: page.nav
                    shell: page.shell
                    navId: "mfa-verify"
                    flat: true
                    height: accountCard.controlHeight
                    radius: Math.min(width / 2, accountCard.controlRadius)
                    text: "我已发送"
                    reveal: page.reveal
                    onClicked: app.accountAction("verify")
                }
                Action {
                    nav: page.nav
                    shell: page.shell
                    navId: "mfa-cancel"
                    flat: true
                    height: accountCard.controlHeight
                    radius: Math.min(width / 2, accountCard.controlRadius)
                    text: "取消验证"
                    reveal: page.reveal
                    onClicked: app.accountAction("cancel")
                }
            }
        }
        Column {
            visible: !page.logged && app.account.phase !== "mfa"
            spacing: 24
            width: parent.width
            Action {
                visible: app.account.qr_login_available === true && !page.qr.id
                nav: page.nav
                shell: page.shell
                navId: "account-qr"
                flat: true
                height: accountCard.controlHeight
                radius: Math.min(width / 2, accountCard.controlRadius)
                text: "手机扫码登录"
                reveal: page.reveal
                busy: app.accountBusy
                onClicked: app.accountAction("qr/start")
            }
            Flow {
                visible: !!page.qr.id
                width: parent.width
                spacing: 20
                Image {
                    id: qrImage
                    source: page.qr.image || ""
                    visible: source.toString() !== "" && status !== Image.Error
                    width: Math.min(240, parent.width)
                    height: width
                    fillMode: Image.PreserveAspectFit
                }
                Column {
                    width: !qrImage.visible || parent.width < 510 ? parent.width : parent.width - qrImage.width - parent.spacing
                    spacing: accountCard.actionSpacing
                    UiText {
                        width: parent.width
                        wrapMode: Text.Wrap
                        rawText: page.qr.state === "scanned" ? "已扫码，请在手机上确认"
                            : page.qr.state === "expired" ? "二维码已过期，请重新获取。"
                            : !qrImage.visible ? "二维码未显示，可重新获取或用手机号登录。"
                            : "使用红果 App 扫码登录"
                        font.pixelSize: 20
                        color: "#f1f1f3"
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "qr-refresh"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: "重新获取"
                        reveal: page.reveal
                        onClicked: app.accountAction("qr/start")
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "qr-cancel"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: "取消"
                        reveal: page.reveal
                        onClicked: app.accountAction("qr/cancel", {
                            id: page.qr.id
                        })
                    }
                }
            }
            Column {
                width: parent.width
                spacing: accountCard.actionSpacing
                UiText {
                    x: accountCard.textOffset
                    width: parent.width - 2 * x
                    rawText: "手机号登录"
                    color: "#f1f1f3"
                    font.pixelSize: 21
                    font.weight: Font.DemiBold
                }
                Flow {
                    width: parent.width
                    spacing: accountCard.actionSpacing
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-country"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: page.country
                        reveal: page.reveal
                        onClicked: shell.chooseCountry(v => page.country = v)
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-phone"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: page.phone || "请输入手机号"
                        reveal: page.reveal
                        onClicked: shell.input("手机号", page.phone, v => page.phone = v, true)
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-scan"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: "扫码输入"
                        icon: "scan"
                        reveal: page.reveal
                        onClicked: shell.scanInput("phone", v => page.phone = v, page.country)
                    }
                }
                Flow {
                    width: parent.width
                    spacing: accountCard.actionSpacing
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-code-send"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: app.account.retry_after > 0 ? app.account.retry_after + "s 后重新获取" : "获取验证码"
                        reveal: page.reveal
                        enabled: page.phoneValid && !(app.account.retry_after > 0) && !app.accountBusy
                        busy: app.accountBusy
                        onClicked: app.accountAction("send-code", {
                            phone: page.phone,
                            country_code: page.country
                        })
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-code"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: page.code || "验证码"
                        reveal: page.reveal
                        onClicked: shell.input("短信验证码", page.code, v => page.code = v, true)
                    }
                    Action {
                        nav: page.nav
                        shell: page.shell
                        navId: "account-login"
                        flat: true
                        height: accountCard.controlHeight
                        radius: Math.min(width / 2, accountCard.controlRadius)
                        text: "登录"
                        reveal: page.reveal
                        enabled: page.phoneValid && /^\d{4,8}$/.test(page.code) && !app.accountBusy
                        onClicked: app.accountAction("login", {
                            phone: page.phone,
                            country_code: page.country,
                            code: page.code
                        })
                    }
                }
            }
            UiText {
                visible: !!app.account.error
                x: accountCard.textOffset
                width: parent.width - 2 * x
                wrapMode: Text.Wrap
                rawText: app.account.error || ""
                color: "#ffb5af"
                font.pixelSize: 16
            }
        }
    }
    SectionCard {
        id: syncCard
        width: page.panelWidth
        title: "云同步"
        description: page.logged ? "同步状态：" + ((app.account.sync || {}).state || "等待同步")
            : "未登录 · 记录保存在本机"
        Flow {
            width: parent.width
            spacing: syncCard.actionSpacing
            Action {
                nav: page.nav
                shell: page.shell
                navId: "sync-now"
                flat: true
                height: syncCard.controlHeight
                radius: Math.min(width / 2, syncCard.controlRadius)
                text: "立即同步"
                enabled: page.logged && !app.accountBusy
                reveal: page.reveal
                onClicked: app.accountAction("sync")
            }
            Action {
                nav: page.nav
                shell: page.shell
                navId: "sync-import"
                flat: true
                height: syncCard.controlHeight
                radius: Math.min(width / 2, syncCard.controlRadius)
                text: "合并登录前记录"
                enabled: page.logged && !app.accountBusy
                reveal: page.reveal
                onClicked: app.accountAction("import-history")
            }
        }
        UiText {
            x: syncCard.textOffset
            width: parent.width - 2 * x
            wrapMode: Text.Wrap
            lineHeight: 1.4
            rawText: "收藏、点赞、观看历史和进度会同步。同一部剧保留较新的进度，不删除登录前的记录。"
            color: "#b8b8bf"
            font.pixelSize: 16
        }
    }
}
