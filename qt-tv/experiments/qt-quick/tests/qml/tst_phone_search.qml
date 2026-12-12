import QtQuick
import QtTest
import "../../ui"
Item {
    QtObject { id:runtime;property bool ready:false;property bool desktop:true;property string version:"0.4.1-qt";property string platform:"darwin";property string locale:"zh-CN";function translate(t,l){return t;} }
    QtObject {
        id:mockApp;property string section:"home";property var calls:[];property var preferences:({});property var searches:[];property string lastToast:""
        function pref(k,f){return preferences[k]===undefined?f:preferences[k];}
        function setPref(k,v){const p=Object.assign({},preferences);p[k]=v;preferences=p;}
        function request(path,params,body,done,method){calls=calls.concat([{path:path,params:params,body:body,done:done,method:method}]);}
        function search(q){searches=searches.concat([q]);}
        function toast(q){lastToast=q;}
    }
    QtObject {
        id:mockShell;property bool active:true;property bool opened:false;property bool details:false;property var modals:[];property var modalSpec:({});property var shown:[];property var consent:null
        function showPanel(s){shown=shown.concat([s]);modalSpec=s;modals=[s];}
        function closePanel(done){modals=[];modalSpec={};if(done)done();}
        function confirm(title,message,action,label){consent=action;}
        function scanInput(kind,done){}
    }
    QtObject { id:mockNav;property string focused:"";function set(id){focused=id;return true;} }
    Component {id:factory;PhoneSearch {app:mockApp;shell:mockShell;nav:mockNav} }
    TestCase {
        name:"PhoneSearch";when:windowShown
        property var service
        function init(){runtime.ready=false;mockApp.section="home";mockApp.calls=[];mockApp.preferences={};mockApp.searches=[];mockShell.active=true;mockShell.opened=false;mockShell.details=false;mockShell.modals=[];mockShell.shown=[];mockShell.modalSpec={};mockShell.consent=null;service=factory.createObject(parent);runtime.ready=true;}
        function cleanup(){service.destroy();wait(0);runtime.ready=false;}
        function call(path){const matches=mockApp.calls.filter(x=>x.path===path);verify(matches.length>0,path);return matches[matches.length-1];}
        function start(){mockApp.section="browse";service.startPhone(false);call('/api/v1/search/phone').done({session:"one",qr:"data:test",state:"waiting"},"");}
        function test_singleCreateAndLateRetirement(){mockApp.section="browse";service.startPhone(true);service.startPhone(true);compare(mockApp.calls.filter(x=>x.path==='/api/v1/search/phone').length,1);const pending=call('/api/v1/search/phone');mockApp.section="home";pending.done({session:"late",qr:"data:test",state:"waiting"},"");compare(service.phoneSession,"");compare(call('/api/v1/search/phone').method,"DELETE");compare(mockShell.shown.length,0);}
        function test_repeatedQueryAndModalGate(){start();service.pollPhone();call('/api/v1/search/phone').done({state:"completed",id:1,value:"长生"},"");compare(mockApp.searches.length,1);service.pollPhone();compare(call('/api/v1/search/phone').params.ack,1);call('/api/v1/search/phone').done({state:"completed",id:1,value:"长生"},"");compare(mockApp.searches.length,1);mockShell.modals=[{}];mockShell.modalSpec={kind:"unrelated"};service.pollPhone();compare(call('/api/v1/search/phone').params.ready,"0");call('/api/v1/search/phone').done({state:"waiting"},"");mockShell.modals=[];service.pollPhone();call('/api/v1/search/phone').done({state:"completed",id:2,value:"重生"},"");compare(mockApp.searches.length,2);}
        function test_qrDismissLeavesLeaseButLeavingPageRetires(){start();service.showPhoneQr();compare(mockShell.modalSpec.kind,"phone-search");mockShell.closePanel();compare(service.phoneSession,"one");mockApp.section="rank";compare(service.phoneSession,"");compare(call('/api/v1/search/phone').method,"DELETE");mockApp.section="browse";verify(service.phoneCreating);}
        function test_pollFailureRetiresAfterBoundedRetries(){start();for(let i=0;i<3;i++){service.pollPhone();call('/api/v1/search/phone').done({},"offline");}compare(service.phoneSession,"");compare(service.phoneWanted,false);verify(mockApp.lastToast.indexOf("中断")>=0);}
    }
}
