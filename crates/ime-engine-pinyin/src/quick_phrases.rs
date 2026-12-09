// Copyright © 2026 立方田 <managecode@gmail.com>
//! Dynamic date/time expansion and user-defined quick phrases (offline, zero network).

use std::collections::HashMap;
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};

use ime_core::{Candidate, CandidateId};

#[derive(Clone, Debug, Default)]
pub struct QuickPhrases {
    custom: HashMap<String, Vec<String>>,
}

impl QuickPhrases {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn load_tsv(&mut self, path: &Path) {
        let Ok(content) = std::fs::read_to_string(path) else {
            return;
        };
        for line in content
            .lines()
            .filter(|line| !line.trim().is_empty() && !line.trim_start().starts_with('#'))
        {
            let mut fields = line.splitn(2, '\t');
            let Some(trigger) = fields
                .next()
                .map(str::trim)
                .filter(|value| !value.is_empty())
            else {
                continue;
            };
            let Some(text) = fields
                .next()
                .map(str::trim)
                .filter(|value| !value.is_empty())
            else {
                continue;
            };
            self.add(trigger, text);
        }
    }

    pub fn add(&mut self, trigger: &str, text: &str) {
        let key = trigger.to_ascii_lowercase();
        let entries = self.custom.entry(key).or_default();
        if !entries.iter().any(|existing| existing == text) {
            entries.push(text.to_owned());
        }
    }

    #[must_use]
    pub fn lookup(&self, normalized: &str) -> Vec<Candidate> {
        let mut results = Vec::new();
        if let Some(entries) = self.custom.get(normalized) {
            for (index, text) in entries.iter().enumerate() {
                results.push(Candidate {
                    id: CandidateId(format!("pinyin-quick:custom:{index}:{text}")),
                    display_text: text.clone(),
                    commit_text: text.clone(),
                    language: Some("zh-CN".to_owned()),
                    source: "pinyin.quick".to_owned(),
                    score: 100.0,
                    annotation: Some("快捷短语".to_owned()),
                    learning_allowed: false,
                });
            }
        }
        let now = current_local_datetime();
        match normalized {
            "rq" | "riqi" => {
                let iso = format!("{:04}-{:02}-{:02}", now.year, now.month, now.day);
                let cn = format!("{}年{}月{}日", now.year, now.month, now.day);
                results.push(dynamic_candidate("date-iso", iso, "日期"));
                results.push(dynamic_candidate("date-cn", cn, "日期"));
            }
            "sj" | "shijian" => {
                let hm = format!("{:02}:{:02}", now.hour, now.minute);
                let hms = format!("{:02}:{:02}:{:02}", now.hour, now.minute, now.second);
                results.push(dynamic_candidate("time-hm", hm, "时间"));
                results.push(dynamic_candidate("time-hms", hms, "时间"));
            }
            "xq" | "xingqi" => {
                const WEEKDAYS: [&str; 7] = [
                    "星期日",
                    "星期一",
                    "星期二",
                    "星期三",
                    "星期四",
                    "星期五",
                    "星期六",
                ];
                let label = WEEKDAYS[now.weekday as usize].to_owned();
                results.push(dynamic_candidate("weekday", label, "星期"));
            }
            _ => {}
        }
        results
    }
}

fn dynamic_candidate(tag: &str, text: String, annotation: &str) -> Candidate {
    Candidate {
        id: CandidateId(format!("pinyin-quick:{tag}:{text}")),
        display_text: text.clone(),
        commit_text: text,
        language: Some("zh-CN".to_owned()),
        source: "pinyin.quick".to_owned(),
        score: 50.0,
        annotation: Some(annotation.to_owned()),
        learning_allowed: false,
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct DateTime {
    year: i32,
    month: u32,
    day: u32,
    hour: u32,
    minute: u32,
    second: u32,
    weekday: u32, // 0 = Sunday .. 6 = Saturday
}

fn current_local_datetime() -> DateTime {
    let unix_seconds = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0_i64, |d| i64::try_from(d.as_secs()).unwrap_or(0));
    let offset_seconds = local_utc_offset_seconds(unix_seconds);
    datetime_from_unix(unix_seconds.saturating_add(offset_seconds))
}

fn datetime_from_unix(seconds: i64) -> DateTime {
    let days = seconds.div_euclid(86_400);
    let secs_of_day = u32::try_from(seconds.rem_euclid(86_400)).unwrap_or(0);
    let hour = secs_of_day / 3600;
    let minute = (secs_of_day % 3600) / 60;
    let second = secs_of_day % 60;
    // 1970-01-01 was Thursday (4).
    let weekday = u32::try_from((days + 4).rem_euclid(7)).unwrap_or(0);
    // Howard Hinnant's civil_from_days algorithm (exact Gregorian calendar).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = u32::try_from(z - era * 146_097).unwrap_or(0);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = i64::from(yoe) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = i32::try_from(y + i64::from(month <= 2)).unwrap_or(1970);
    DateTime {
        year,
        month,
        day,
        hour,
        minute,
        second,
        weekday,
    }
}

/// Safe, zero-unsafe local UTC offset reader: checks `ZHIMO_TZ_OFFSET_MINUTES`,
/// then `/etc/localtime` `TZif` standard offset if present, falling back to UTC.
fn local_utc_offset_seconds(unix_seconds: i64) -> i64 {
    if let Ok(minutes) = std::env::var("ZHIMO_TZ_OFFSET_MINUTES") {
        if let Ok(parsed) = minutes.trim().parse::<i64>() {
            return parsed.clamp(-14 * 60, 14 * 60) * 60;
        }
    }
    if let Ok(bytes) = std::fs::read("/etc/localtime") {
        if let Some(offset) = parse_tzif_offset(&bytes, unix_seconds) {
            return offset;
        }
    }
    0
}

fn parse_tzif_offset(bytes: &[u8], unix_seconds: i64) -> Option<i64> {
    if bytes.len() < 44 || &bytes[0..4] != b"TZif" {
        return None;
    }
    let version = bytes[4];
    let mut pos = 0_usize;
    let mut use_64 = false;
    if version == b'2' || version == b'3' {
        // Skip v1 header + body to reach v2 64-bit block.
        let v1_isut = u32::from_be_bytes(bytes.get(20..24)?.try_into().ok()?) as usize;
        let v1_isstd = u32::from_be_bytes(bytes.get(24..28)?.try_into().ok()?) as usize;
        let v1_leap = u32::from_be_bytes(bytes.get(28..32)?.try_into().ok()?) as usize;
        let v1_time = u32::from_be_bytes(bytes.get(32..36)?.try_into().ok()?) as usize;
        let v1_type = u32::from_be_bytes(bytes.get(36..40)?.try_into().ok()?) as usize;
        let v1_char = u32::from_be_bytes(bytes.get(40..44)?.try_into().ok()?) as usize;
        let v2_start = 44_usize
            .checked_add(v1_time.checked_mul(5)?)?
            .checked_add(v1_type.checked_mul(6)?)?
            .checked_add(v1_char)?
            .checked_add(v1_leap.checked_mul(8)?)?
            .checked_add(v1_isstd)?
            .checked_add(v1_isut)?;
        if bytes.get(v2_start..v2_start + 4) == Some(b"TZif") {
            pos = v2_start;
            use_64 = true;
        }
    }
    let time_cnt = u32::from_be_bytes(bytes.get(pos + 32..pos + 36)?.try_into().ok()?) as usize;
    let type_cnt = u32::from_be_bytes(bytes.get(pos + 36..pos + 40)?.try_into().ok()?) as usize;
    if type_cnt == 0 {
        return None;
    }
    let time_size = if use_64 { 8_usize } else { 4_usize };
    let times_start = pos + 44;
    let types_idx_start = times_start.checked_add(time_cnt.checked_mul(time_size)?)?;
    let ttinfo_start = types_idx_start.checked_add(time_cnt)?;
    let mut chosen_type = 0_usize;
    for i in 0..time_cnt {
        let offset = times_start + i * time_size;
        let transition = if use_64 {
            i64::from_be_bytes(bytes.get(offset..offset + 8)?.try_into().ok()?)
        } else {
            i64::from(i32::from_be_bytes(
                bytes.get(offset..offset + 4)?.try_into().ok()?,
            ))
        };
        if transition <= unix_seconds {
            chosen_type = usize::from(*bytes.get(types_idx_start + i)?);
        } else {
            break;
        }
    }
    if chosen_type >= type_cnt {
        return None;
    }
    let tt_pos = ttinfo_start + chosen_type * 6;
    let utoff = i32::from_be_bytes(bytes.get(tt_pos..tt_pos + 4)?.try_into().ok()?);
    Some(i64::from(utoff))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn computes_known_gregorian_date_and_weekday() {
        // 2026-12-09 13:20:23 UTC is Wednesday (3).
        let dt = datetime_from_unix(1_796_822_423);
        assert_eq!(dt.year, 2026);
        assert_eq!(dt.month, 12);
        assert_eq!(dt.day, 9);
        assert_eq!(dt.hour, 13);
        assert_eq!(dt.minute, 20);
        assert_eq!(dt.second, 23);
        assert_eq!(dt.weekday, 3);
    }

    #[test]
    fn expands_dynamic_date_time_and_custom_phrases() {
        let mut quick = QuickPhrases::new();
        quick.add("yx", "managecode@gmail.com");
        let custom = quick.lookup("yx");
        assert_eq!(custom.len(), 1);
        assert_eq!(custom[0].commit_text, "managecode@gmail.com");
        assert_eq!(quick.lookup("rq").len(), 2);
        assert_eq!(quick.lookup("sj").len(), 2);
        assert_eq!(quick.lookup("xq").len(), 1);
    }
}
