// Copyright © 2026 立方田 <managecode@gmail.com>
//! Double Pinyin (Shuangpin) decoders for Xiaohe, Ziranma, and Microsoft schemes.

use std::collections::HashSet;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ShuangpinScheme {
    #[default]
    Quanpin = 0,
    Xiaohe = 1,
    Ziranma = 2,
    Microsoft = 3,
}

impl ShuangpinScheme {
    #[must_use]
    pub const fn from_code(code: u32) -> Option<Self> {
        match code {
            0 => Some(Self::Quanpin),
            1 => Some(Self::Xiaohe),
            2 => Some(Self::Ziranma),
            3 => Some(Self::Microsoft),
            _ => None,
        }
    }
}

fn initial_for(scheme: ShuangpinScheme, key: char) -> &'static str {
    match (scheme, key) {
        (ShuangpinScheme::Quanpin, _) => "",
        (_, 'u') => "sh",
        (_, 'i') => "ch",
        (_, 'v') => "zh",
        (_, 'b') => "b",
        (_, 'p') => "p",
        (_, 'm') => "m",
        (_, 'f') => "f",
        (_, 'd') => "d",
        (_, 't') => "t",
        (_, 'n') => "n",
        (_, 'l') => "l",
        (_, 'g') => "g",
        (_, 'k') => "k",
        (_, 'h') => "h",
        (_, 'j') => "j",
        (_, 'q') => "q",
        (_, 'x') => "x",
        (_, 'r') => "r",
        (_, 'z') => "z",
        (_, 'c') => "c",
        (_, 's') => "s",
        (_, 'y') => "y",
        (_, 'w') => "w",
        _ => "",
    }
}

fn finals_for(scheme: ShuangpinScheme, key: char) -> &'static [&'static str] {
    match scheme {
        ShuangpinScheme::Quanpin => &[],
        ShuangpinScheme::Xiaohe => match key {
            'q' => &["iu"],
            'w' => &["ei"],
            'e' => &["e"],
            'r' => &["uan"],
            't' => &["ue", "ve"],
            'y' => &["un"],
            'u' => &["u"],
            'i' => &["i"],
            'o' => &["o", "uo"],
            'p' => &["ie"],
            'a' => &["a"],
            's' => &["ong", "iong"],
            'd' => &["ai"],
            'f' => &["en"],
            'g' => &["eng"],
            'h' => &["ang"],
            'j' => &["an"],
            'k' => &["ing", "uai"],
            'l' => &["iang", "uang"],
            'z' => &["ou"],
            'x' => &["ia", "ua"],
            'c' => &["ao"],
            'v' => &["ui", "v"],
            'b' => &["in"],
            'n' => &["iao"],
            'm' => &["ian"],
            _ => &[],
        },
        ShuangpinScheme::Ziranma => match key {
            'q' => &["iu"],
            'w' => &["ia", "ua"],
            'e' => &["e"],
            'r' => &["uan", "er"],
            't' => &["ue", "ve"],
            'y' => &["uai", "ing"],
            'u' => &["u"],
            'i' => &["i"],
            'o' => &["o", "uo"],
            'p' => &["un"],
            'a' => &["a"],
            's' => &["ong", "iong"],
            'd' => &["iang", "uang"],
            'f' => &["en"],
            'g' => &["eng"],
            'h' => &["ang"],
            'j' => &["an"],
            'k' => &["ao"],
            'l' => &["ai"],
            'z' => &["ei"],
            'x' => &["ie"],
            'c' => &["iao"],
            'v' => &["ui", "v"],
            'b' => &["ou"],
            'n' => &["in"],
            'm' => &["ian"],
            _ => &[],
        },
        ShuangpinScheme::Microsoft => match key {
            'q' => &["iu"],
            'w' => &["ia", "ua"],
            'e' => &["e"],
            'r' => &["uan", "er"],
            't' => &["ue", "ve"],
            'y' => &["uai", "v"],
            'u' => &["u"],
            'i' => &["i"],
            'o' => &["o", "uo"],
            'p' => &["un"],
            'a' => &["a"],
            's' => &["ong", "iong"],
            'd' => &["iang", "uang"],
            'f' => &["en"],
            'g' => &["eng"],
            'h' => &["ang"],
            'j' => &["an"],
            'k' => &["ao"],
            'l' => &["ai"],
            'z' => &["ei"],
            'x' => &["ie"],
            'c' => &["iao"],
            'v' => &["ui", "ve"],
            'b' => &["ou"],
            'n' => &["in"],
            'm' => &["ian"],
            ';' => &["ing"],
            _ => &[],
        },
    }
}

fn zero_initial(scheme: ShuangpinScheme, first: char, second: char) -> Option<&'static str> {
    match (scheme, first, second) {
        (_, 'a', 'a') | (ShuangpinScheme::Microsoft, 'o', 'a') => Some("a"),
        (_, 'a', 'i') | (ShuangpinScheme::Microsoft, 'o', 'l') => Some("ai"),
        (_, 'a', 'n') | (ShuangpinScheme::Microsoft, 'o', 'j') => Some("an"),
        (ShuangpinScheme::Xiaohe | ShuangpinScheme::Ziranma, 'a', 'h')
        | (ShuangpinScheme::Microsoft, 'o', 'h') => Some("ang"),
        (_, 'a', 'o') | (ShuangpinScheme::Microsoft, 'o', 'k') => Some("ao"),
        (_, 'e', 'e') | (ShuangpinScheme::Microsoft, 'o', 'e') => Some("e"),
        (_, 'e', 'i') | (ShuangpinScheme::Microsoft, 'o', 'z') => Some("ei"),
        (_, 'e', 'n') | (ShuangpinScheme::Microsoft, 'o', 'f') => Some("en"),
        (ShuangpinScheme::Xiaohe | ShuangpinScheme::Ziranma, 'e', 'g')
        | (ShuangpinScheme::Microsoft, 'o', 'g') => Some("eng"),
        (_, 'e', 'r') | (ShuangpinScheme::Microsoft, 'o', 'r') => Some("er"),
        (_, 'o', 'o') => Some("o"),
        (_, 'o', 'u') | (ShuangpinScheme::Microsoft, 'o', 'b') => Some("ou"),
        _ => None,
    }
}

fn decode_pair(
    scheme: ShuangpinScheme,
    first: char,
    second: char,
    valid_syllables: &HashSet<&'static str>,
) -> Vec<String> {
    let mut out = Vec::new();
    if let Some(zero) = zero_initial(scheme, first, second) {
        if valid_syllables.contains(zero) {
            out.push(zero.to_owned());
        }
    }
    let init = initial_for(scheme, first);
    if !init.is_empty() {
        for &fin in finals_for(scheme, second) {
            let candidate = format!("{init}{fin}");
            if valid_syllables.contains(candidate.as_str()) && !out.contains(&candidate) {
                out.push(candidate);
            }
        }
    }
    out
}

/// Decodes a double-pinyin input into up to 8 candidate full-pinyin strings
/// (apostrophe-delimited at syllable boundaries for clean lookup/segmentation).
pub(super) fn decode_input(
    scheme: ShuangpinScheme,
    input: &str,
    valid_syllables: &HashSet<&'static str>,
) -> Vec<String> {
    if scheme == ShuangpinScheme::Quanpin || input.is_empty() || input.len() > 40 {
        return Vec::new();
    }
    let cleaned: Vec<char> = input
        .chars()
        .filter(|c| c.is_ascii_alphabetic() || (scheme == ShuangpinScheme::Microsoft && *c == ';'))
        .map(|c| c.to_ascii_lowercase())
        .collect();
    if cleaned.len() < 2 {
        return Vec::new();
    }
    let mut results = vec![String::new()];
    let mut index = 0;
    while index + 1 < cleaned.len() {
        let options = decode_pair(scheme, cleaned[index], cleaned[index + 1], valid_syllables);
        if options.is_empty() {
            return Vec::new();
        }
        let mut next = Vec::new();
        for prefix in &results {
            for option in &options {
                let combined = if prefix.is_empty() {
                    option.clone()
                } else {
                    format!("{prefix}'{option}")
                };
                next.push(combined);
                if next.len() >= 8 {
                    break;
                }
            }
            if next.len() >= 8 {
                break;
            }
        }
        results = next;
        index += 2;
    }
    if index < cleaned.len() {
        // Trailing single key: append its initial as prefix so partial typing stays responsive.
        let tail = initial_for(scheme, cleaned[index]);
        let suffix = if tail.is_empty() {
            cleaned[index].to_string()
        } else {
            tail.to_owned()
        };
        for item in &mut results {
            item.push('\'');
            item.push_str(&suffix);
        }
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_syllables() -> HashSet<&'static str> {
        HashSet::from([
            "ni", "hao", "zhong", "guo", "shuang", "pin", "zhi", "mo", "an", "ai", "wo", "shi",
        ])
    }

    #[test]
    fn decodes_xiaohe_shuangpin() {
        let valid = sample_syllables();
        // Xiaohe: nihc -> ni'hao, vsgo -> zhong'guo, ulpb -> shuang'pin, vimo -> zhi'mo
        assert!(decode_input(ShuangpinScheme::Xiaohe, "nihc", &valid).contains(&"ni'hao".into()));
        assert!(decode_input(ShuangpinScheme::Xiaohe, "vsgo", &valid).contains(&"zhong'guo".into()));
        assert!(
            decode_input(ShuangpinScheme::Xiaohe, "ulpb", &valid).contains(&"shuang'pin".into())
        );
        assert!(decode_input(ShuangpinScheme::Xiaohe, "vimo", &valid).contains(&"zhi'mo".into()));
    }

    #[test]
    fn decodes_ziranma_and_microsoft_shuangpin() {
        let valid = sample_syllables();
        // Ziranma: nik -> ni? no, ni + hk -> ni'hao; vsgo -> zhong'guo
        assert!(decode_input(ShuangpinScheme::Ziranma, "nihk", &valid).contains(&"ni'hao".into()));
        assert!(
            decode_input(ShuangpinScheme::Ziranma, "vsgo", &valid).contains(&"zhong'guo".into())
        );
        assert!(decode_input(ShuangpinScheme::Microsoft, "nihk", &valid).contains(&"ni'hao".into()));
        assert!(decode_input(ShuangpinScheme::Microsoft, "oj", &valid).contains(&"an".into()));
    }
}
