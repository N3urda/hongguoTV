import QtQuick

Item {
    id: service
    visible: false
    property var shell
    property var app
    property var nav
    property bool phoneWanted: false
    property bool phoneCreating: false
    property bool phonePollPending: false
    property bool phoneShowPending: false
    property string phoneSession: ""
    property string phoneQr: ""
    property int phoneAck: 0
    property int phoneGeneration: 0
    property int phoneFailures: 0
    readonly property bool phonePage: app.section === "browse" && shell.active && !shell.opened
    readonly property bool canReceive: phonePage && !(shell.progress>0) && !shell.details && (!shell.modals.length || shell.modalSpec.kind === "phone-search")
    function showPhoneQr() {
        if (!phoneSession || !phonePage) return;
        if (shell.modals.length && shell.modalSpec.kind === "phone-search") return;
        Qt.inputMethod.hide();
        shell.showPanel({kind:"phone-search",title:"手机找剧",width:660,height:740,image:phoneQr,
            message:"手机和电视连接同一网络。扫码后 5 分钟内可连续发送剧名。离开找剧页面后失效。",options:[]});
    }
    function startPhone(showQr) {
        phoneWanted = true; phoneShowPending = phoneShowPending || showQr;
        if (!phonePage || !runtime.ready) return;
        if (phoneSession) { if (showQr) showPhoneQr(); return; }
        if (phoneCreating) return;
        phoneCreating = true;
        const generation = phoneGeneration;
        app.request('/api/v1/search/phone', {}, {}, (d,e) => {
            phoneCreating = false;
            if (generation !== phoneGeneration || !phonePage || !phoneWanted) {
                if (d.session) app.request('/api/v1/search/phone',{session:d.session},null,function(){},"DELETE");
                if (phonePage && phoneWanted) Qt.callLater(()=>startPhone(false));
                return;
            }
            if (e || !d.session || !d.qr || d.state !== "waiting") {
                phoneWanted = false; phoneShowPending = false;
                shell.confirm("手机找剧暂不可用", e || "请重试，或改用一次性扫码输入。", ()=>shell.scanInput("search",v=>receiveQuery(v)),"一次性扫码",false);
                return;
            }
            phoneSession=d.session; phoneQr=d.qr; phoneAck=0; phoneFailures=0;
            if (phoneShowPending) { phoneShowPending=false; showPhoneQr(); }
        });
    }
    function receiveQuery(value) {
        if (!phonePage) return;
        const execute=()=>{Qt.inputMethod.hide();app.search(value);Qt.callLater(()=>nav.set("search-input"));};
        if (shell.modals.length && shell.modalSpec.kind === "phone-search") shell.closePanel(execute);
        else execute();
    }
    function stopPhone() {
        ++phoneGeneration; phonePollPending=false; phoneShowPending=false;
        const old=phoneSession; phoneSession="";phoneQr="";phoneAck=0;
        if (old) app.request('/api/v1/search/phone',{session:old},null,function(){},"DELETE");
    }
    function pollPhone() {
        if (!phoneSession || phonePollPending || !phonePage) return;
        phonePollPending=true;
        const id=phoneSession, generation=phoneGeneration, ready=canReceive;
        app.request('/api/v1/search/phone',{session:id,ack:phoneAck,ready:ready?"1":"0"},null,(d,e)=>{
            if (generation!==phoneGeneration || id!==phoneSession) return;
            phonePollPending=false;
            if (e) { if (++phoneFailures>=3) {stopPhone();phoneWanted=false;app.toast("手机找剧连接中断，请重新扫码");} return; }
            phoneFailures=0;
            if (d.state!=="waiting" && d.state!=="completed") {stopPhone();phoneWanted=false;app.toast("手机入口已过期，请重新扫码");return;}
            if (d.state==="completed" && Number(d.id)>phoneAck && typeof d.value==="string" && d.value.trim() && d.value.length<=100 && !/[\x00-\x1f\x7f-\x9f]/.test(d.value) && canReceive) {
                phoneAck=Number(d.id);receiveQuery(d.value);
            }
        });
    }
    onPhonePageChanged: {
        if (!phonePage) stopPhone();
        else if (phoneWanted) startPhone(false);
    }
    Timer { interval:900; repeat:true; running:service.phonePage && service.phoneSession!==""; onTriggered:service.pollPhone() }
    Component.onDestruction: stopPhone()
}
