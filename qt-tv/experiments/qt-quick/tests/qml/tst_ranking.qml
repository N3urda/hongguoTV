import QtQuick
import QtTest
import "../../Ranking.js" as Rank

TestCase {
    name: "RankingCardData"
    function test_layout_centres_wide_and_preserves_compact_width() {
        for (const [view, group, card, inset] of [[1600,1160,976,220],[1000,936,752,32],[512,512,512,0]]) {
            const l = Rank.layout(view);
            compare(l.groupWidth, group);
            compare(l.cardWidth, card);
            compare(l.inset, inset);
            compare(l.inset, view - (l.inset + l.groupWidth));
            compare(l.rail + l.cardWidth, l.groupWidth);
        }
    }
    function test_uses_provider_rank_and_pagination_fallback() {
        compare(Rank.position({rank: "3"}, 0), 3)
        compare(Rank.position({rank: 0}, 47), 48)
        compare(Rank.position({}, 0), 1)
    }
    function test_ranking_metric_follows_the_active_board() {
        const data = {heat:"热度 800 万", favorite_text:"30 万", like_text:"20 万"};
        compare(Rank.metric(data, "热播榜"), "热度 800 万")
        compare(Rank.metric(data, "收藏榜"), "收藏 30 万")
        compare(Rank.metric(data, "点赞榜"), "点赞 20 万")
        compare(Rank.metric({}, "热播榜"), "")
        compare(Rank.metric({heat:"热度 800 万"}, "收藏榜"), "")
    }
    function test_does_not_invent_metadata_or_play_unavailable_titles() {
        compare(Rank.metadata({episode_count:0, score:"", tags:[]}), "")
        compare(Rank.metadata({episode_count:80, score:"8.6分", tags:["都市","都市","短剧"]}), "全80集 · 评分 8.6 · 都市")
        compare(Rank.primary({upcoming:true}).kind, "detail")
        compare(Rank.primary({playable:false}).kind, "detail")
        compare(Rank.primary({upcoming:true, reservation_id:"10", reserved:true}).label, "取消预约")
        compare(Rank.primary({actor_id:"20"}).label, "作品")
    }
}
