// Copyright © 2026 立方田 <managecode@gmail.com>
//! Bounded dictionary beam search. This is not a contextual language model.
use super::{reading_matches, Candidate, CandidateId, LearningModel, LookupInput};

const BEAM: usize = 12;

#[derive(Clone, Default)]
struct Path {
    text: String,
    reading: String,
    score: f64,
    words: usize,
}

fn learned_phrase_entries(learning: &LearningModel) -> Vec<super::LexiconEntry> {
    // Canonical syllable records only: abbreviations must never become false word boundaries.
    learning
        .iter_records()
        .filter(|r| {
            r.effective_weight() > 0
                && r.key.value.chars().count() > 1
                && r.key.input_signature.split('\'').count() == r.key.value.chars().count()
                && r.key
                    .input_signature
                    .chars()
                    .all(|c| c.is_ascii_lowercase() || c == '\'')
        })
        .map(|r| super::LexiconEntry {
            pinyin: super::normalized_pinyin(&r.key.input_signature),
            t9: super::t9_signature(&r.key.input_signature),
            display_pinyin: r.key.input_signature.replace('\'', " "),
            text: r.key.value.clone(),
            weight: 1000,
        })
        .collect()
}

fn is_valid_sentence_input(input: &str) -> bool {
    (4..=64).contains(&input.len())
        && input.is_ascii()
        && !input.starts_with('\'')
        && !input.contains("''")
        && input
            .bytes()
            .all(|c| c.is_ascii_lowercase() || (b'2'..=b'9').contains(&c) || c == b'\'')
}

fn ranked_span_entries<'a>(
    raw: &str,
    selected: Option<&str>,
    learning: &LearningModel,
    learned_index: &std::collections::HashMap<&'a str, Vec<&'a super::LexiconEntry>>,
) -> Vec<(&'a super::LexiconEntry, f64)> {
    let Some(lookup) = LookupInput::new(raw) else {
        return Vec::new();
    };
    let signature = super::learning_signature(raw);
    let mut entries = lookup
        .entries()
        .iter()
        .copied()
        .take_while(|entry| lookup.exact(entry))
        .chain(
            learned_index
                .get(signature.as_str())
                .into_iter()
                .flatten()
                .copied(),
        )
        .filter(|entry| reading_matches(entry, raw, selected))
        .collect::<Vec<_>>();
    entries.sort_by(|a, b| {
        learning
            .score(&signature, &b.text)
            .cmp(&learning.score(&signature, &a.text))
            .then_with(|| b.weight.cmp(&a.weight))
            .then_with(|| a.text.cmp(&b.text))
    });
    let mut seen = std::collections::HashSet::new();
    entries.retain(|e| seen.insert((&e.pinyin, &e.text)));
    entries
        .into_iter()
        .take(4)
        .map(|entry| {
            let bonus = f64::from(
                u8::try_from(learning.score(&signature, &entry.text).clamp(0, 20)).unwrap_or(20),
            ) * 0.1;
            // Strip the static reference-lexicon tie-break bonus so single characters
            // from reference_lexicon do not clamp to identical weights and outscore real phrases.
            let base_weight = if entry.weight > super::REFERENCE_PRIORITY_BONUS {
                (entry.weight - super::REFERENCE_PRIORITY_BONUS).max(1)
            } else {
                entry.weight.max(1)
            };
            let char_count = entry.text.chars().count();
            let phrase_bonus = if char_count > 1 {
                f64::from(u16::try_from(char_count - 1).unwrap_or(16)) * 2.5
            } else {
                0.0
            };
            let score =
                f64::from(base_weight.clamp(1, 50_000_000)).ln() - 16.0 + phrase_bonus + bonus;
            (entry, score)
        })
        .collect()
}

pub(super) fn decode(
    input: &str,
    selected: Option<&str>,
    learning: &LearningModel,
) -> Vec<Candidate> {
    // Bound work on each keystroke; never consume an invalid or incomplete suffix.
    if !is_valid_sentence_input(input) {
        return Vec::new();
    }
    let mut beams = vec![Vec::<Path>::new(); input.len() + 1];
    let learned = learned_phrase_entries(learning);
    let mut learned_index = std::collections::HashMap::<&str, Vec<&super::LexiconEntry>>::new();
    for entry in &learned {
        learned_index.entry(&entry.pinyin).or_default().push(entry);
        learned_index.entry(&entry.t9).or_default().push(entry);
    }
    beams[0].push(Path::default());
    for start in 0..input.len() {
        if beams[start].is_empty() {
            continue;
        }
        prune(&mut beams[start]);
        let paths = beams[start].clone();
        for end in start + 1..=(start + 24).min(input.len()) {
            if input.as_bytes()[end - 1] == b'\'' {
                continue;
            }
            let raw = &input[start..end];
            let next = if input.as_bytes().get(end) == Some(&b'\'') {
                end + 1
            } else {
                end
            };
            let span_selected = if start == 0 { selected } else { None };
            for (entry, score) in ranked_span_entries(raw, span_selected, learning, &learned_index)
            {
                for path in &paths {
                    beams[next].push(Path {
                        text: format!("{}{}", path.text, entry.text),
                        reading: if path.reading.is_empty() {
                            entry.display_pinyin.clone()
                        } else {
                            format!("{} {}", path.reading, entry.display_pinyin)
                        },
                        score: path.score + score,
                        words: path.words + 1,
                    });
                }
            }
            if beams[next].len() > BEAM * 8 {
                prune(&mut beams[next]);
            }
        }
    }
    let mut complete = beams.pop().unwrap_or_default();
    prune(&mut complete);
    complete
        .into_iter()
        .filter(|path| path.words > 1)
        .take(5)
        .map(|path| Candidate {
            id: CandidateId(format!("pinyin-sentence:{}", path.text)),
            display_text: path.text.clone(),
            commit_text: path.text,
            language: Some("zh-CN".into()),
            source: "pinyin.reference.sentence".into(),
            score: path.score,
            annotation: Some(path.reading),
            learning_allowed: true,
        })
        .collect()
}

fn prune(paths: &mut Vec<Path>) {
    paths.sort_by(|a, b| {
        b.score
            .total_cmp(&a.score)
            .then_with(|| a.text.cmp(&b.text))
    });
    let mut seen = std::collections::HashSet::new();
    paths.retain(|path| seen.insert(path.text.clone()));
    paths.truncate(BEAM);
}
