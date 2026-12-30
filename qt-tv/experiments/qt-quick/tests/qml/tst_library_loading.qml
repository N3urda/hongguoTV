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
        property var bodies: []
        property var queries: []
        function requestScope() { return null; }
        function cancelScope(scope) {}
        function resolve(path) { return path; }
        signal response(int id, var data, string error)
        signal startupChanged()
        function preference(key, fallback) {
            return key === "startupPage" ? "history" : fallback;
        }
        function request(path, params, body, method, owner) {
            requests = requests.concat(path);
            bodies = bodies.concat([body]);
            queries = queries.concat([params]);
            return requests.length;
        }
    }
    Component {
        id: factory
        Store {}
    }
    TestCase {
        name: "LibraryLoading"
        property var store
        function init() {
            runtime.requests = [];
            runtime.bodies = [];
            runtime.queries = [];
            store = factory.createObject(parent);
        }
        function cleanup() {
            store.destroy();
            wait(0);
        }
        function failedVideo() {
            store.play({series_id:"one",vid:"100"},1,0,false,true);
            runtime.response(1,{path:"/failed",mode:"range",quality:"1080P",decoder_recovery:true,
                video_width:1280,video_height:720},"");
            verify(store.retryCompatible(32200,true));
            compare(runtime.queries[1].decoder_limit,"719");
            compare(runtime.queries[1].vid,"100");
            verify(!store.retryCompatible(32200,true));
        }
        function test_decoderRecoveryKeepsEpisodeAndPosition() {
            failedVideo();
            runtime.response(2,{path:"/lower",mode:"range",quality:"480P",decoder_recovery:true,
                video_width:480,video_height:854},"");
            compare(store.pendingResume,32200);
            compare(store.mediaUrl,"/lower");
            compare(store.episode,1);
            verify(store.retryCompatible(33000,true));
            compare(runtime.queries[2].decoder_limit,"479");
        }
        function test_decoderRecoveryDoesNotOverrideNewEpisode() {
            failedVideo();
            store.play({series_id:"two",vid:"200"},1,0,false,true);
            verify(!runtime.queries[2].decoder_limit);
            runtime.response(3,{path:"/new",mode:"range"},"");
            runtime.response(2,{path:"/old",mode:"range",decoder_recovery:true,
                video_width:480,video_height:854},"");
            compare(store.mediaUrl,"/new");
            compare(store.currentVid,"200");
        }
        function test_decoderRecoveryStopsAfterFullRoute() {
            failedVideo();
            runtime.response(2,{},"no lower tier");
            const idx=runtime.requests.findIndex((path,i)=>i>1 && path==="/api/v1/play/info");
            verify(idx>=2);
            compare(runtime.queries[idx].mode,"full");
            runtime.response(idx+1,{path:"/full",mode:"full"},"");
            compare(store.pendingResume,32200);
            verify(!store.retryCompatible(32200,true));
        }
        function test_partialQualityPreviewRestartsForegroundLookup() {
            const item = {series_id:"one", vid:"100"};
            store.warmPreview(item);
            runtime.response(1, {mode:"range", path:"/720.mp4", quality:"720P", quality_provisional:true}, "");
            store.play(item, 1, 0, false, true);
            compare(runtime.requests.length, 2);
            verify(store.mediaLoading);
            runtime.response(2, {mode:"range", path:"/1080.mp4", quality:"1080P", qualities:["1080P","720P"]}, "");
            compare(store.playInfo.quality, "1080P");
            compare(store.mediaUrl, "/1080.mp4");
        }
        function test_preview_only_resolves_source_until_promoted() {
            const item = {series_id: "one", vid: "100", title: "一"};
            store.play(item, 1, 0, false, true);
            compare(runtime.requests.join(","), "/api/v1/play/info");
            runtime.response(1, {path: "/stream.mp4"}, "");
            verify(!store.mediaLoading);
            const generation = store.mediaGeneration;
            store.promotePreview();
            compare(runtime.requests.join(","), "/api/v1/play/info,/api/v1/series/detail,/api/v1/series/seasons");
            compare(store.mediaGeneration, generation);
            compare(store.mediaUrl, "/stream.mp4");
            store.promotePreview();
            compare(runtime.requests.length, 3);
        }
        function test_preview_fallback_or_retarget_preserves_latest_source() {
            store.play({series_id: "one", vid: "100"}, 1, 0, false, true);
            runtime.response(1, {}, "过期");
            compare(runtime.requests[1], "/api/v1/series/detail");
            runtime.response(2, {episodes:[{index:1,video_id:"101"}]}, "");
            compare(runtime.queries[2].vid, "101");
            store.retargetPreview({series_id:"two"});
            verify(store.abandonedPreview);
            store.play({series_id:"two",vid:"200"}, 1, 0, false, true);
            runtime.response(3, {path:"/obsolete.mp4"}, "");
            verify(store.mediaLoading);
            runtime.response(4, {path:"/current.mp4"}, "");
            compare(store.mediaUrl,"/current.mp4");
            verify(!store.abandonedPreview);
        }
        function test_historyBoundedLocalPages() {
            const rows = [null, {last_played_at: 5000}, {drama:{}, last_played_at: 5001}];
            for (let i=1; i<=1000; i++)
                rows.push({last_played_at:i, drama:{series_id:String(i),title:"剧"+i},
                           episode:4,video_id:"v"+i,position:42,duration:90,completed:false});
            store.load("history");
            runtime.response(1, {entries: rows}, "");
            compare(store.libraryRows.length, 1000);
            compare(store.items.length, 42);
            const first = store.items[0];
            compare(first.series_id, "1000");
            compare(first.resume_video_id, "v1000");
            compare(first.resume_position, 42);
            for (let n=0; n<30 && store.hasMore; n++) store.more();
            verify(!store.hasMore);
            compare(store.items.length, 1000);
            verify(store.items[0] === first);
            compare(store.items[999].series_id, "1");
            compare(runtime.requests.length, 1);
            store.load("favorites");
            compare(store.libraryRows.length, 0);
            runtime.response(2, {entries:rows}, "");
            compare(store.items.length, 0);
            verify(!store.hasMore);
        }
        function test_historyStartupWaitsForItsOwnRead() {
            store.initialize();
            compare(runtime.requests.filter(path => path === "/api/v1/library").length, 1);
            verify(store.loading);
            runtime.response(1, {entries: []}, "");
            verify(!store.loading);
        }
        function test_supersedingReadSettlesPageWithLatestResult() {
            store.load("favorites");
            store.readLibrary();
            runtime.response(1, {entries: []}, "");
            verify(store.loading);
            runtime.response(2, {entries: [{drama: {series_id: "one"}, favorite_at: 1}]}, "");
            verify(!store.loading);
            compare(store.items.length, 1);
        }
        function test_progressCoalescesAndReadWaitsForLastSave() {
            const drama = {series_id:"123", title:"测试剧"};
            store.playingItem = drama;
            store.episode = 4;
            store.currentVid = "456";
            store.saveProgress(32000,90000);
            store.saveProgress(32000,90000);
            store.saveProgress(42000,90000);
            store.saveProgress(56000,90000);
            compare(store.libraryEntry(drama).position,56);
            let read = false;
            store.readLibrary(() => { read = true; });
            compare(runtime.requests.length,1);
            compare(runtime.queries[0].ack,"1");
            runtime.response(1,{saved:true},"");
            compare(runtime.bodies[1].position,56);
            runtime.response(2,{saved:true},"");
            compare(runtime.requests.length,3);
            verify(!read);
            runtime.response(3,{entries:[{drama:drama,episode:4,position:56}]},"");
            verify(read);
            store.saveProgress(56000,90000);
            compare(runtime.requests.length,3);
        }
        function test_progressRetryAfterFailureAndIgnoreStaleRead() {
            const drama = {series_id:"123",title:"测试剧"};
            store.playingItem=drama;
            store.currentVid="456";
            store.readLibrary();
            store.saveProgress(12000,60000);
            runtime.response(1,{entries:[]},"");
            compare(store.libraryEntry(drama).position,12);
            runtime.response(2,{},"磁盘已满");
            store.saveProgress(12000,60000);
            compare(runtime.requests.length,3);
        }
        function test_partialDirectoryAndExplicitLocks() {
            const drama = {series_id:"123",episode_count:6,episodes:[
                {index:4,video_id:"104",locked:true,locked_inferred:true},
                {index:2,video_id:"102",locked:true}]};
            verify(!store.episodeLocked(4,drama));
            verify(store.episodeLocked(2,drama));
            store.play(drama,5,0,false);
            compare(runtime.requests[0],"/api/v1/series/detail");
            runtime.response(1,{episodes:[{index:5,video_id:"105"}]},"");
            verify(runtime.queries.some(q=>q.vid==="105"));
        }
        function test_libraryWritesExcludeDetailAndResumeFields() {
            const item = {
                series_id: "123", title: "测试剧", score: 8.7, intro: "剧".repeat(1200),
                episodes: [{video_id: "456"}], actors: [{id: "789"}],
                related: [], reviews: [], resume_position: 5
            };
            store.playingItem = item;
            store.currentVid = "456";
            store.saveProgress(5000, 60000);
            store.toggleLibrary("favorite", item);
            for (const body of runtime.bodies) {
                compare(body.drama.score, "8.7");
                compare(body.drama.intro.length, 1000);
                compare(Object.keys(body.drama).sort().join(","), "intro,score,series_id,title");
            }
            compare(runtime.bodies[0].video_id, "456");
            compare(runtime.bodies[0].position, 5);
            compare(runtime.bodies[1].value, true);
        }
        function test_resumeUsesRecordedEpisodeWhileDirectoryFails() {
            const drama = {series_id: "123", title: "测试剧", content_type: "1003"};
            store.library = [{drama: drama, episode: 4, video_id: "8050010", position: 32.4, last_played_at: 50}];
            store.section = "history";
            store.applyLibrary();
            compare(store.items[0].resume_video_id, "8050010");
            store.play(store.items[0], 4, 32400, false);
            compare(runtime.requests[0], "/api/v1/play/info");
            compare(runtime.queries[0].vid, "8050010");
            compare(runtime.queries[1].playback_directory, "1");
            compare(runtime.queries[1].content_type, "1003");
            runtime.response(2, {}, "目录不可用");
            verify(store.mediaLoading);
            runtime.response(1, {path: "/test.mp4"}, "");
            compare(store.pendingResume, 32400);
            compare(store.mediaError, "");
            verify(!store.mediaLoading);
        }
        function test_failedResumeHintRecoversUsingExactDirectoryIndex() {
            const drama = {series_id: "123", title: "测试剧", resume_episode: 4, resume_video_id: "8050010"};
            store.play(drama, 4, 32400, false);
            runtime.response(1, {}, "旧集 ID 已失效");
            verify(store.mediaLoading);
            runtime.response(2, {episodes:[{index:1,video_id:"first"},{index:4,video_id:"correct"}]}, "");
            compare(runtime.requests[3], "/api/v1/play/info");
            compare(runtime.queries[3].vid, "correct");
            runtime.response(4, {path: "/test.mp4"}, "");
            compare(store.mediaError, "");
        }
        function test_otherEpisodeNeverUsesRecordedId() {
            store.play({series_id: "123", resume_episode: 4, resume_video_id: "8050010"}, 5, 0, false);
            compare(runtime.requests[0], "/api/v1/series/detail");
            runtime.response(1, {episodes: [{index:1,video_id:"first"},{index:4,video_id:"old"}]}, "");
            compare(store.mediaError, "没有可播放的剧集");
            verify(!runtime.requests.includes("/api/v1/play/info"));
        }
        function test_libraryFailureLeavesRetryableError() {
            store.load("history");
            runtime.response(1, {}, "offline");
            verify(!store.loading);
            compare(store.error, "offline");
            store.load("history");
            runtime.response(2, {entries: []}, "");
            verify(!store.loading);
            compare(store.error, "");
        }
    }
}
