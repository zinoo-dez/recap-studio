use std::collections::HashSet;
use std::sync::OnceLock;

use serde::{Deserialize, Serialize};

const EMBEDDED_OKF_JSON: &str = include_str!("../../../../knowledge/okf/recap_studio.okf.json");

#[derive(Debug, Clone, Deserialize)]
pub struct OkfDocument {
    pub okf_version: String,
    pub domain: String,
    #[serde(default)]
    pub language: Vec<String>,
    #[serde(default)]
    pub knowledge_areas: std::collections::BTreeMap<String, OkfArea>,
    #[serde(default)]
    pub faqs: Vec<OkfFaq>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OkfArea {
    pub title: String,
    #[serde(default)]
    pub title_my: String,
    #[serde(default)]
    pub policies: Vec<OkfRawItem>,
    #[serde(default)]
    pub procedures: Vec<OkfRawItem>,
    #[serde(default)]
    pub sops: Vec<OkfRawItem>,
    #[serde(default)]
    pub tips: Vec<OkfRawItem>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OkfRawItem {
    pub id: String,
    pub topic: String,
    #[serde(default)]
    pub topic_my: String,
    pub content: String,
    #[serde(default)]
    pub content_my: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub question_variants: Vec<String>,
    #[serde(default = "default_roles")]
    pub allowed_roles: Vec<String>,
    #[serde(default)]
    pub requires_live_data: bool,
    #[serde(default)]
    pub ui_route: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct OkfFaq {
    pub id: String,
    pub question: String,
    #[serde(default)]
    pub question_my: String,
    pub answer: String,
    #[serde(default)]
    pub answer_my: String,
    pub domain: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default = "default_roles")]
    pub allowed_roles: Vec<String>,
    #[serde(default)]
    pub requires_live_data: bool,
}

fn default_roles() -> Vec<String> {
    vec!["*".to_string()]
}

#[derive(Debug, Clone, Serialize)]
pub struct OkfEntry {
    pub id: String,
    pub domain: String,
    pub title: String,
    pub title_my: String,
    pub content: String,
    pub content_my: String,
    pub tags: Vec<String>,
    pub question_variants: Vec<String>,
    pub allowed_roles: Vec<String>,
    pub requires_live_data: bool,
    pub ui_route: Option<String>,
}

#[derive(Debug, Clone)]
pub struct OkfMatch {
    pub entry: OkfEntry,
    pub score: f64,
}

#[derive(Debug, Clone)]
pub struct OkfRouteOutcome {
    pub top: Option<OkfMatch>,
    pub runner_up: Option<OkfMatch>,
    pub ambiguous_cross_domain: bool,
}

/// Normalizes Myanmar/English query text: strips zero-width noise, converts Myanmar digits,
/// removes punctuation (`။`, `၊`, `?`, `!`, `.`, `,`), and lowercases ASCII.
pub fn normalize_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut prev_space = true;
    for ch in raw.chars() {
        if matches!(ch, '\u{200B}' | '\u{200C}' | '\u{200D}' | '\u{FEFF}') {
            continue;
        }
        let mapped = match ch {
            '၀' => '0',
            '၁' => '1',
            '၂' => '2',
            '၃' => '3',
            '၄' => '4',
            '၅' => '5',
            '၆' => '6',
            '၇' => '7',
            '၈' => '8',
            '၉' => '9',
            '။' | '၊' | '?' | '!' | '.' | ',' | '"' | '\'' => ' ',
            other => other.to_ascii_lowercase(),
        };
        if mapped.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else {
            out.push(mapped);
            prev_space = false;
        }
    }
    out.trim().to_string()
}

/// Extracts overlapping character 3-grams (for Myanmar & fuzzy matching) plus ASCII words (>=2 chars).
pub fn extract_trigrams_and_words(normalized: &str) -> HashSet<String> {
    let mut set = HashSet::new();
    for word in normalized.split_whitespace() {
        if word.is_ascii() && word.len() >= 2 {
            set.insert(word.to_string());
        }
        let chars: Vec<char> = word.chars().collect();
        if chars.len() >= 3 {
            for win in chars.windows(3) {
                set.insert(win.iter().collect());
            }
        } else if !chars.is_empty() {
            set.insert(word.to_string());
        }
    }
    set
}

pub fn trigram_jaccard(a: &HashSet<String>, b: &HashSet<String>) -> f64 {
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    let inter = a.intersection(b).count() as f64;
    let union = a.union(b).count() as f64;
    if union == 0.0 { 0.0 } else { inter / union }
}

/// Validates an OKF v2 JSON document: unique IDs, non-empty content/tags, and Myanmar translations.
pub fn validate_okf_document(doc: &OkfDocument) -> Result<Vec<OkfEntry>, String> {
    if doc.okf_version.trim().is_empty() {
        return Err("missing okf_version".to_string());
    }
    let require_my = doc.language.iter().any(|l| l == "my");
    let mut seen_ids = HashSet::new();
    let mut entries = Vec::new();

    for (area_key, area) in &doc.knowledge_areas {
        for raw in area
            .policies
            .iter()
            .chain(area.procedures.iter())
            .chain(area.sops.iter())
            .chain(area.tips.iter())
        {
            if !seen_ids.insert(raw.id.clone()) {
                return Err(format!("duplicate OKF id: {}", raw.id));
            }
            if raw.topic.trim().is_empty() || raw.content.trim().is_empty() {
                return Err(format!("empty topic/content for {}", raw.id));
            }
            if raw.tags.is_empty() {
                return Err(format!("empty tags for {}", raw.id));
            }
            if require_my && (raw.topic_my.trim().is_empty() || raw.content_my.trim().is_empty()) {
                return Err(format!("missing Myanmar translation for {}", raw.id));
            }
            entries.push(OkfEntry {
                id: raw.id.clone(),
                domain: area_key.clone(),
                title: raw.topic.clone(),
                title_my: raw.topic_my.clone(),
                content: raw.content.clone(),
                content_my: raw.content_my.clone(),
                tags: raw.tags.clone(),
                question_variants: raw.question_variants.clone(),
                allowed_roles: raw.allowed_roles.clone(),
                requires_live_data: raw.requires_live_data,
                ui_route: raw.ui_route.clone(),
            });
        }
    }

    for faq in &doc.faqs {
        if !seen_ids.insert(faq.id.clone()) {
            return Err(format!("duplicate OKF faq id: {}", faq.id));
        }
        if faq.tags.is_empty() {
            return Err(format!("empty tags for {}", faq.id));
        }
        if require_my && (faq.question_my.trim().is_empty() || faq.answer_my.trim().is_empty()) {
            return Err(format!("missing Myanmar translation for {}", faq.id));
        }
        entries.push(OkfEntry {
            id: faq.id.clone(),
            domain: faq.domain.clone(),
            title: faq.question.clone(),
            title_my: faq.question_my.clone(),
            content: faq.answer.clone(),
            content_my: faq.answer_my.clone(),
            tags: faq.tags.clone(),
            question_variants: vec![faq.question.clone(), faq.question_my.clone()],
            allowed_roles: faq.allowed_roles.clone(),
            requires_live_data: faq.requires_live_data,
            ui_route: None,
        });
    }

    Ok(entries)
}

/// Returns the cached, pre-validated OKF v2 knowledge entries.
pub fn cached_okf_entries() -> &'static [OkfEntry] {
    static INDEX: OnceLock<Vec<OkfEntry>> = OnceLock::new();
    INDEX.get_or_init(|| {
        serde_json::from_str::<OkfDocument>(EMBEDDED_OKF_JSON)
            .ok()
            .and_then(|doc| validate_okf_document(&doc).ok())
            .unwrap_or_default()
    })
}

/// Scores a query against all role-permitted OKF entries using the `/ai-engineer` weighted formula:
/// `exactOrVariantMatch (+0.70) + topicPhraseMatch (+0.35) + matchedTags (<=0.45) + 0.25 * trigramJaccard`.
pub fn score_okf_query(raw_query: &str, user_role: &str) -> OkfRouteOutcome {
    let norm_q = normalize_text(raw_query);
    let q_grams = extract_trigrams_and_words(&norm_q);

    let mut ranked: Vec<OkfMatch> = Vec::new();
    for entry in cached_okf_entries() {
        let role_ok = entry
            .allowed_roles
            .iter()
            .any(|r| r == "*" || r.eq_ignore_ascii_case(user_role));
        if !role_ok {
            continue;
        }

        let mut score = 0.0_f64;

        // 1. Exact or canonical question variant match (+0.70)
        let variant_hit = entry.question_variants.iter().any(|v| {
            let nv = normalize_text(v);
            !nv.is_empty() && (norm_q == nv || norm_q.contains(&nv) || nv.contains(&norm_q))
        });
        if variant_hit && norm_q.chars().count() >= 6 {
            score += 0.70;
        }

        // 2. Topic phrase match (+0.35)
        let norm_t = normalize_text(&entry.title);
        let norm_t_my = normalize_text(&entry.title_my);
        if (!norm_t.is_empty() && norm_q.contains(&norm_t))
            || (!norm_t_my.is_empty() && norm_q.contains(&norm_t_my))
        {
            score += 0.35;
        }

        // 3. Weighted distinct tag matches (capped at +0.45)
        let mut tag_score = 0.0_f64;
        for tag in &entry.tags {
            let nt = normalize_text(tag);
            if !nt.is_empty() && norm_q.contains(&nt) {
                tag_score += if nt.chars().count() >= 6 { 0.20 } else { 0.15 };
            }
        }
        score += tag_score.min(0.45);

        // 4. Trigram Jaccard fuzzy similarity on header (0.00..0.25)
        let header = format!("{norm_t} {norm_t_my}");
        let h_grams = extract_trigrams_and_words(&header);
        score += 0.25 * trigram_jaccard(&q_grams, &h_grams);

        let capped = score.min(1.0);
        if capped > 0.05 {
            ranked.push(OkfMatch {
                entry: entry.clone(),
                score: capped,
            });
        }
    }

    ranked.sort_by(|a, b| {
        b.score
            .partial_cmp(&a.score)
            .unwrap_or(std::cmp::Ordering::Equal)
    });

    let top = ranked.first().cloned();
    let runner_up = ranked.get(1).cloned();
    let ambiguous_cross_domain = match (&top, &runner_up) {
        (Some(t), Some(r)) => t.entry.domain != r.entry.domain && (t.score - r.score).abs() < 0.05,
        _ => false,
    };

    OkfRouteOutcome {
        top,
        runner_up,
        ambiguous_cross_domain,
    }
}
