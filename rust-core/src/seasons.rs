// SPDX-License-Identifier: GPL-3.0-only
use super::{RelatedWork, Series};

pub(super) fn order(title: &str, rows: &mut [RelatedWork]) {
    let stem = title_stem(title_season(title).map_or(title, |(stem, _)| stem));
    rows.sort_by_cached_key(|row| {
        let (title, index) = title_season(&row.series.title).unwrap_or((&row.series.title, None));
        let candidate = title_stem(title);
        let index = if row.season_index > 0 {
            row.season_index
        } else {
            index.unwrap_or(1)
        };
        (candidate != stem, candidate, index)
    });
}

/// Accept only a unique, released, consecutive season of the same work.
pub(super) fn following<'a>(current: &Series, rows: &'a [RelatedWork]) -> Option<&'a RelatedWork> {
    let (title, number) = title_season(&current.title)?;
    let next = number.unwrap_or(1).checked_add(1)?;
    let stem = title_stem(title);
    if stem.is_empty() {
        return None;
    }
    let mut candidates = rows.iter().filter(|row| {
        if row.upcoming || row.series.id == current.id {
            return false;
        }
        let Some((title, inferred)) = title_season(&row.series.title) else {
            return false;
        };
        let index = if row.season_index > 0 {
            Some(row.season_index)
        } else {
            inferred
        };
        index == Some(next)
            && inferred.is_none_or(|number| number == next)
            && title_stem(title) == stem
    });
    let candidate = candidates.next()?;
    candidates.next().is_none().then_some(candidate)
}

fn title_stem(value: &str) -> String {
    value
        .chars()
        .filter(|ch| {
            !ch.is_whitespace()
                && !"：:。，、,.！!？?；;—–-·《》〈〉「」『』【】（）()[]".contains(*ch)
        })
        .collect()
}

fn title_season(value: &str) -> Option<(&str, Option<u32>)> {
    let value = value.trim();
    let regular = value.strip_suffix('季');
    let edition = value
        .strip_suffix("完结篇")
        .or_else(|| value.strip_suffix("完結篇"));
    let Some(prefix) = regular.or_else(|| edition?.trim_end().strip_suffix('季')) else {
        return Some((value, None));
    };
    let start = prefix.trim_end_matches(|ch: char| {
        ch.is_ascii_digit() || "零〇一二两三四五六七八九十百".contains(ch)
    });
    if prefix.len() == start.len() {
        return Some((value, None));
    }
    if regular.is_none() && !start.ends_with('第') {
        return Some((value, None));
    }
    let numeric = &prefix[start.len()..];
    let number = if numeric.bytes().all(|c| c.is_ascii_digit()) {
        numeric.parse().ok()?
    } else {
        let mut total = 0u32;
        let mut part = 0u32;
        for ch in numeric.chars() {
            match ch {
                '十' | '百' => {
                    total = total.checked_add(part.max(1) * if ch == '十' { 10 } else { 100 })?;
                    part = 0;
                }
                '两' => part = 2,
                '〇' => part = 0,
                _ => {
                    part = "零一二三四五六七八九"
                        .chars()
                        .position(|digit| digit == ch)? as u32
                }
            }
        }
        total.checked_add(part)?
    };
    (number > 0).then_some((start.strip_suffix('第').unwrap_or(start), Some(number)))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn series(id: &str, title: &str) -> Series {
        Series {
            id: id.into(),
            title: title.into(),
            cover: String::new(),
            badge: String::new(),
            description: String::new(),
            tags: Vec::new(),
        }
    }

    #[test]
    fn opens_only_a_unique_published_next_season_with_matching_metadata() {
        let current = series("123", "全球死考：刚下刑场你让我去考试一季");
        let second = RelatedWork {
            series: series("234", "全球死考：刚下刑场你让我去考试二季"),
            upcoming: false,
            season: String::new(),
            season_index: 2,
        };
        assert_eq!(
            following(&current, std::slice::from_ref(&second))
                .unwrap()
                .series
                .id,
            "234"
        );
        let mut another = second.clone();
        another.series.id = "345".into();
        assert!(following(&current, &[second.clone(), another]).is_none());
        assert!(
            following(
                &current,
                &[RelatedWork {
                    season_index: 3,
                    ..second.clone()
                }]
            )
            .is_none()
        );
        assert!(
            following(
                &current,
                &[RelatedWork {
                    upcoming: true,
                    ..second.clone()
                }]
            )
            .is_none()
        );
        assert!(
            following(
                &current,
                &[RelatedWork {
                    series: series("234", "全球死考：罪名不朽二季"),
                    ..second
                }]
            )
            .is_none()
        );
        assert_eq!(title_season("短剧第四十季"), Some(("短剧", Some(40))));
        assert_eq!(title_season("短剧第三季完结篇"), Some(("短剧", Some(3))));
        assert_eq!(title_season("短剧第三季 完結篇"), Some(("短剧", Some(3))));
        assert_eq!(
            title_season("爱在第三季的我们"),
            Some(("爱在第三季的我们", None))
        );
        assert_eq!(
            title_season("短剧三季完结篇"),
            Some(("短剧三季完结篇", None))
        );
    }

    #[test]
    fn finale_is_ordered_and_selected_with_its_series() {
        let current = series("1", "短剧第二季");
        let work = |id, title| RelatedWork {
            series: series(id, title),
            upcoming: false,
            season: String::new(),
            season_index: 0,
        };
        let mut rows = [
            work("8", "爱在第三季的我们"),
            work("4", "短剧第四季"),
            work("3", "短剧第三季完结篇"),
        ];
        order(&current.title, &mut rows);
        assert_eq!(
            rows.each_ref().map(|work| work.series.id.as_str()),
            ["3", "4", "8"]
        );
        assert_eq!(following(&current, &rows).unwrap().series.id, "3");
    }
}
