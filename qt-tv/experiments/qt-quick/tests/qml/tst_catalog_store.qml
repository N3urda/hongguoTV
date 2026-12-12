import QtQuick
import QtTest
import "../../ui"

Item {
    QtObject {
        id: runtime
        property bool ready: false
        property bool windowedInput: false
        property QtObject offline: QtObject {
            property string activeKey: ""
            signal finished(string message)
        }
        property var requests: []
        property int cancelled: 0
        signal response(int id, var data, string error)
        signal startupChanged()
        function requestScope() { return ({}); }
        function cancelScope(scope) { cancelled++; }
        function request(path, params, body, method, owner) {
            requests.push({path, params, owner});
            return requests.length;
        }
    }
    Component { id: factory; Store {} }
    TestCase {
        name: "CatalogStore"
        property var app
        function init() {
            runtime.requests = [];
            runtime.cancelled = 0;
            app = factory.createObject(parent);
        }
        function cleanup() { app.destroy(); }
        function test_append_restores_snapshot_with_first_header_and_latest_cursor() {
            app.load("rank");
            runtime.response(1, {items:[{series_id:"one"},{actor_id:42}], ranks:[{id:"all"}], has_more:true, next_offset:24}, "");
            const row=app.items[0], header=app.schema;
            compare(app.items[1].series_id,"42");
            app.more();
            compare(runtime.requests[1].params.offset,24);
            runtime.response(2,{items:[{series_id:"one"},{series_id:"three"}], ranks:[{id:"wrong"}], has_more:true,next_offset:48},"");
            compare(app.items.map(d=>d.series_id).join(","),"one,42,three");
            verify(app.items[0]===row);
            verify(app.schema===header);
            app.load("settings");
            app.load("rank");
            compare(runtime.requests.length,2);
            verify(app.items[0]===row);
            compare(app.schema.ranks[0].id,"all");
            app.more();
            compare(runtime.requests[2].params.offset,48);
            runtime.response(3,{items:[{series_id:"one"}],has_more:true,next_offset:72},"");
            verify(!app.hasMore);
            app.load("settings"); app.load("rank");
            verify(!app.hasMore);
        }
        function test_superseded_catalog_never_commits_into_new_route() {
            app.load("home");
            const homepage=runtime.requests[0].owner;
            app.load("browse");
            compare(runtime.cancelled,1);
            verify(homepage!==runtime.requests[1].owner);
            runtime.response(1,{items:[{series_id:"old"}]},"");
            verify(app.loading);
            compare(app.items.length,0);
            runtime.response(2,{items:[{series_id:"new"}]},"");
            compare(app.items[0].series_id,"new");
            verify(!app.loading);
        }
    }
}
