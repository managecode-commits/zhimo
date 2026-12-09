// Copyright © 2026 立方田 <managecode@gmail.com>
//! Bounded fuzzy-pinyin expansion (disabled by default for deterministic exact matching).

use std::collections::HashSet;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FuzzyConfig {
    pub bits: u32,
}

impl FuzzyConfig {
    pub const Z_ZH: u32 = 1 << 0;
    pub const C_CH: u32 = 1 << 1;
    pub const S_SH: u32 = 1 << 2;
    pub const L_N: u32 = 1 << 3;
    pub const F_H: u32 = 1 << 4;
    pub const R_L: u32 = 1 << 5;
    pub const AN_ANG: u32 = 1 << 6;
    pub const EN_ENG: u32 = 1 << 7;
    pub const IN_ING: u32 = 1 << 8;
    pub const IAN_IANG: u32 = 1 << 9;
    pub const UAN_UANG: u32 = 1 << 10;
    pub const ALL: u32 = (1 << 11) - 1;

    #[must_use]
    pub const fn from_bits(bits: u32) -> Self {
        Self {
            bits: bits & Self::ALL,
        }
    }

    #[must_use]
    pub const fn is_empty(self) -> bool {
        self.bits == 0
    }

    #[must_use]
    const fn has(self, flag: u32) -> bool {
        (self.bits & flag) != 0
    }
}

fn fuzzy_syllable_variants(
    config: FuzzyConfig,
    syllable: &str,
    valid: &HashSet<&'static str>,
) -> Vec<String> {
    let mut initials = vec![syllable.to_owned()];
    let initial_rules: [(u32, &str, &str); 6] = [
        (FuzzyConfig::Z_ZH, "zh", "z"),
        (FuzzyConfig::C_CH, "ch", "c"),
        (FuzzyConfig::S_SH, "sh", "s"),
        (FuzzyConfig::L_N, "l", "n"),
        (FuzzyConfig::F_H, "f", "h"),
        (FuzzyConfig::R_L, "r", "l"),
    ];
    for (flag, long_form, short_form) in initial_rules {
        if !config.has(flag) {
            continue;
        }
        let snapshot = initials.clone();
        for item in snapshot {
            if let Some(rest) = item.strip_prefix(long_form) {
                let alt = format!("{short_form}{rest}");
                if !initials.contains(&alt) {
                    initials.push(alt);
                }
            } else if let Some(rest) = item.strip_prefix(short_form) {
                if !item.starts_with(long_form) {
                    let alt = format!("{long_form}{rest}");
                    if !initials.contains(&alt) {
                        initials.push(alt);
                    }
                }
            }
        }
    }
    let final_rules: [(u32, &str, &str); 5] = [
        (FuzzyConfig::IAN_IANG, "iang", "ian"),
        (FuzzyConfig::UAN_UANG, "uang", "uan"),
        (FuzzyConfig::AN_ANG, "ang", "an"),
        (FuzzyConfig::EN_ENG, "eng", "en"),
        (FuzzyConfig::IN_ING, "ing", "in"),
    ];
    let mut results = initials;
    for (flag, long_form, short_form) in final_rules {
        if !config.has(flag) {
            continue;
        }
        let snapshot = results.clone();
        for item in snapshot {
            if let Some(stem) = item.strip_suffix(long_form) {
                let alt = format!("{stem}{short_form}");
                if !results.contains(&alt) {
                    results.push(alt);
                }
            } else if let Some(stem) = item.strip_suffix(short_form) {
                if !item.ends_with(long_form) {
                    let alt = format!("{stem}{long_form}");
                    if !results.contains(&alt) {
                        results.push(alt);
                    }
                }
            }
        }
    }
    results.retain(|item| valid.contains(item.as_str()));
    results
}

fn segment_syllables(input: &str, valid: &HashSet<&'static str>) -> Option<Vec<String>> {
    let mut out = Vec::new();
    for chunk in input.split('\'').filter(|part| !part.is_empty()) {
        let mut pos = 0;
        while pos < chunk.len() {
            let mut matched = None;
            let max_end = (pos + 6).min(chunk.len());
            for end in (pos + 1..=max_end).rev() {
                if valid.contains(&chunk[pos..end]) {
                    matched = Some(&chunk[pos..end]);
                    break;
                }
            }
            let syllable = matched?;
            out.push(syllable.to_owned());
            pos += syllable.len();
        }
    }
    (!out.is_empty()).then_some(out)
}

/// Expands a full-pinyin input into up to 16 fuzzy alternatives (excluding the original input).
pub(super) fn expand_input(
    config: FuzzyConfig,
    input: &str,
    valid: &HashSet<&'static str>,
) -> Vec<String> {
    if config.is_empty()
        || input.is_empty()
        || input.len() > 24
        || !input.chars().all(|c| c.is_ascii_alphabetic() || c == '\'')
    {
        return Vec::new();
    }
    let lowered = input.to_ascii_lowercase();
    let Some(syllables) = segment_syllables(&lowered, valid) else {
        return Vec::new();
    };
    if syllables.len() > 4 {
        return Vec::new();
    }
    let original_joined: String = syllables.concat();
    let mut expanded = vec![String::new()];
    for syllable in &syllables {
        let variants = fuzzy_syllable_variants(config, syllable, valid);
        if variants.is_empty() {
            return Vec::new();
        }
        let mut next = Vec::new();
        for prefix in &expanded {
            for variant in &variants {
                let combined = format!("{prefix}{variant}");
                next.push(combined);
                if next.len() >= 16 {
                    break;
                }
            }
            if next.len() >= 16 {
                break;
            }
        }
        expanded = next;
    }
    expanded.retain(|item| item != &original_joined);
    expanded
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_syllables() -> HashSet<&'static str> {
        HashSet::from([
            "zong", "zhong", "guo", "si", "shi", "nan", "lan", "ni", "li", "jin", "jing",
        ])
    }

    #[test]
    fn expands_configured_fuzzy_pairs_and_skips_unconfigured() {
        let valid = sample_syllables();
        let cfg = FuzzyConfig::from_bits(FuzzyConfig::Z_ZH | FuzzyConfig::IN_ING);
        let z = expand_input(cfg, "zongguo", &valid);
        assert!(z.contains(&"zhongguo".to_owned()));
        let n = expand_input(cfg, "nan", &valid);
        assert!(!n.contains(&"lan".to_owned()));
        let j = expand_input(cfg, "jin", &valid);
        assert!(j.contains(&"jing".to_owned()));
    }
}
