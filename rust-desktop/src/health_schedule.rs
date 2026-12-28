// SPDX-License-Identifier: GPL-3.0-only
//! Asia/Shanghai has a fixed UTC+08:00 offset for the supported contemporary dates.
use anyhow::{Result, ensure};
pub(super) const DAY_MS: u64 = 86_400_000;
const OFFSET: u64 = 8 * 3_600_000;
pub(super) fn day(ms: u64) -> u64 {
    ms.saturating_add(OFFSET) / DAY_MS
}
pub(super) fn minutes(value: &str) -> Result<u64> {
    let bytes = value.as_bytes();
    ensure!(
        bytes.len() == 5
            && bytes[2] == b':'
            && [0, 1, 3, 4].into_iter().all(|i| bytes[i].is_ascii_digit()),
        "每日检查时间应为 HH:MM"
    );
    let hour = u64::from(bytes[0] - b'0') * 10 + u64::from(bytes[1] - b'0');
    let minute = u64::from(bytes[3] - b'0') * 10 + u64::from(bytes[4] - b'0');
    ensure!(hour < 24 && minute < 60, "每日检查时间无效");
    Ok(hour * 60 + minute)
}
fn at(day: u64, minute: u64) -> u64 {
    (day * DAY_MS + minute * 60_000).saturating_sub(OFFSET)
}
pub(super) fn due_day(ms: u64, minute: u64, last: u64) -> Option<u64> {
    let today = day(ms);
    let due = if ms >= at(today, minute) {
        today
    } else {
        today.saturating_sub(1)
    };
    (due > last).then_some(due)
}
pub(super) fn next(ms: u64, minute: u64, last: u64) -> u64 {
    if due_day(ms, minute, last).is_some() {
        return ms;
    }
    at(day(ms).max(last + 1), minute).max(ms)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shanghai_clock_and_missed_day_catchup_are_stable() {
        let day = 20_000;
        let nine = at(day, 540);
        assert_eq!(super::day(nine), day);
        assert_eq!(due_day(nine - 1, 540, day - 1), None);
        assert_eq!(due_day(nine, 540, day - 1), Some(day));
        assert_eq!(due_day(nine, 540, day), None);
        assert_eq!(next(nine, 540, day), nine + DAY_MS);
        // Restart before today's deadline catches up only the most recent missed day.
        assert_eq!(due_day(nine - 1, 540, day - 4), Some(day - 1));
        assert_eq!(due_day(nine - 1, 540, day - 1), None);
        // Manual checks and changing the configured clock never undo the persisted claim.
        assert_eq!(due_day(nine + 3600000, 600, day), None);
        assert_eq!(next(nine, 600, day), at(day + 1, 600));
        for bad in ["9:00", "24:00", "09:60", "ab:cd", ""] {
            assert!(minutes(bad).is_err());
        }
    }
}
