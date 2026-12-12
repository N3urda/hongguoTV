import QtQuick
import QtTest
import "../../ui"

TestCase {
    name: "NavigationRegistry"
    property var owned: []
    QtObject {
        id: mock
        property bool compactNavigationRegistry: true
        property var modals: []
        property var modalItems: []
        property bool opened: false
        property bool details: false
        property int entries: 0
        property var materializer: null
        function enterPage(unused) { entries++; }
        function materializeNavigationTarget(key) { if (materializer) materializer(key); }
    }
    Navigation { id: nav; shell: mock }
    Component {
        id: nodeFactory
        QtObject {
            property string navId: ""
            property string navLayer: "page"
            property int navOrder: 0
            property bool visible: true
            property bool enabled: true
            property bool navEnabled: true
            property int width: 50
            property int height: 50
            property var reveal: null
            property int calls: 0
            function forceActiveFocus(reason) { calls++; }
            function focusedByRemote() { calls++; }
        }
    }
    function node(id, properties) {
        const n = nodeFactory.createObject(null, Object.assign({navId:id}, properties || {}));
        owned.push(n);nav.register(n);return n;
    }
    function modes() { return [{tag:"copy", compact:false}, {tag:"in-place", compact:true}]; }
    function init() { nav.nodes=[];nav.nodeCount=0;nav.current="";nav.layer="page";mock.modals=[];mock.entries=0;mock.materializer=null; }
    function cleanup() { nav.current="";mock.modals=[{}];for(const n of owned){nav.unregister(n);n.destroy();}owned=[];compare(nav.nodeCount,0);compare(nav.nodes.length,0); }
    function test_sidebar_follows_logical_order_without_layout() {
        node("side-third", {navLayer: "sidebar", navOrder: 2})
        node("page-control", {navOrder: 1})
        const first = node("side-first", {navLayer: "sidebar", navOrder: 0, width: 76})
        node("side-hidden", {navLayer: "sidebar", navOrder: 1, enabled: false})
        verify(nav.set(first))
        nav.move(Qt.Key_Down)
        compare(nav.current, "side-third")
        nav.move(Qt.Key_Down)
        compare(nav.current, "side-third")
        first.width = 101
        nav.move(Qt.Key_Up)
        compare(nav.current, "side-first")
        nav.move(Qt.Key_Left)
        compare(nav.current, "side-first")
        nav.move(Qt.Key_Right)
        compare(mock.entries, 1)
    }
    function test_lateRegistrationDoesNotStealFocus() {
        nav.current="late";nav.layer="page";
        const late=node("late"), next=node("next");
        verify(nav.set(next));wait(0);compare(nav.current,"next");
    }
    function test_identity_data() { return modes(); }
    function test_identity(data) {
        mock.compactNavigationRegistry=data.compact;
        const a=node("a"), b=node("b");compare(nav.nodeCount,2);
        const original=nav.nodes;
        nav.register(a);compare(nav.nodeCount,3);
        if(data.compact) verify(nav.nodes === original);
        nav.unregister(a);compare(nav.nodeCount,1);compare(nav.find("b"),b);compare(nav.find("a"),null);
        nav.unregister(a);compare(nav.nodeCount,1);
    }
    function test_hidden_and_recycled_ids_data() { return modes(); }
    function test_hidden_and_recycled_ids(data) {
        mock.compactNavigationRegistry=data.compact;
        const old=node("modal-1-option-0",{visible:false}), active=node("modal-1-option-0");
        compare(nav.find("modal-1-option-0"),active);
        active.navId="modal-2-option-0";compare(nav.find("modal-2-option-0"),active);
        compare(nav.find("modal-1-option-0"),old);
        verify(nav.set(active));compare(nav.current,"modal-2-option-0");compare(active.calls,2);
        active.enabled=false;verify(!nav.set(active));
    }
    function test_lazy_creation_data() { return modes(); }
    function test_lazy_creation(data) {
        mock.compactNavigationRegistry=data.compact;
        let made=null;mock.materializer=function(key){if(key==="virtual-70"&&!made)made=node(key);};
        verify(nav.set("virtual-70"));compare(nav.current,"virtual-70");compare(nav.nodeCount,1);
        compare(nav.find("virtual-70"),made);compare(nav.nodeCount,1);
    }
    function test_active_replacement_data() { return modes(); }
    function test_active_replacement(data) {
        mock.compactNavigationRegistry=data.compact;
        const a=node("same"), b=node("same",{visible:false});verify(nav.set(a));
        a.visible=false;b.visible=true;nav.unregister(a);
        tryCompare(b,"calls",2);compare(nav.current,"same");compare(mock.entries,0);
    }
    function test_entry_after_removal_data() { return modes(); }
    function test_entry_after_removal(data) {
        mock.compactNavigationRegistry=data.compact;
        const a=node("gone");verify(nav.set(a));nav.unregister(a);tryCompare(mock,"entries",1);
    }
    function test_mode_switch_data() { return modes(); }
    function test_mode_switch(data) {
        mock.compactNavigationRegistry=data.compact;const a=node("a"),b=node("b");
        mock.compactNavigationRegistry=!data.compact;const c=node("c");nav.unregister(b);
        compare(nav.nodes.length,2);compare(nav.nodeCount,2);compare(nav.find("c"),c);compare(nav.find("a"),a);
    }
}
