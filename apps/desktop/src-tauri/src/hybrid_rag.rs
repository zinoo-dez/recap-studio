use std::collections::HashMap;
use std::path::Path;

use crate::okf_router::{cached_okf_entries, extract_trigrams_and_words, normalize_text, trigram_jaccard};

const HASH_DIM: usize = 128;
const RRF_K: f64 = 60.0;

#[derive(Debug, Clone)]
pub struct RagChunk {
    pub source_id: String,
    pub title: String,
    pub text: String,
    pub rrf_score: f64,
}

/// Deterministic 128-dim signed-hash dense embedding over n-grams (offline, zero API cost).
fn hash_embed(normalized: &str) -> [f64; HASH_DIM] {
    let mut vec = [0.0_f64; HASH_DIM];
    for gram in extract_trigrams_and_words(normalized) {
        let mut h: u64 = 0xcbf29ce484222325;
        for b in gram.as_bytes() {
            h ^= u64::from(*b);
            h = h.wrapping_mul(0x100000001b3);
        }
        let idx = (h as usize) % HASH_DIM;
        let sign = if (h >> 63) == 0 { 1.0 } else { -1.0 };
        vec[idx] += sign;
    }
    let norm = vec.iter().map(|v| v * v).sum::<f64>().sqrt();
    if norm > 0.0 {
        for v in &mut vec {
            *v /= norm;
        }
    }
    vec
}

fn cosine_sim(a: &[f64; HASH_DIM], b: &[f64; HASH_DIM]) -> f64 {
    a.iter().zip(b.iter()).map(|(x, y)| x * y).sum()
}

fn load_movie_script_chunks(output_folder: Option<&str>, movie_title: Option<&str>) -> Vec<(String, String, String)> {
    let Some(dir) = output_folder.map(str::trim).filter(|s| !s.is_empty()) else {
        return Vec::new();
    };
    let dir_path = Path::new(dir);
    if !dir_path.is_dir() {
        return Vec::new();
    }

    let mut docs = Vec::new();
    let slug = movie_title
        .map(|t| t.replace(['/', '\\', ':', '*', '?', '"', '<', '>', '|'], "_").trim().to_string())
        .filter(|s| !s.is_empty());

    if let Ok(entries) = std::fs::read_dir(dir_path) {
        for entry in entries.flatten() {
            let path = entry.path();
            let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            let is_script = name.ends_with("_recap_script_full.md") || name == "recap_script_full.md";
            if !is_script {
                continue;
            }
            if let Some(ref s) = slug
                && !name.starts_with(s)
                && name != "recap_script_full.md"
            {
                continue;
            }
            if let Ok(content) = std::fs::read_to_string(&path) {
                // Split master script by "## Part" headings into clean Myanmar-safe chunks
                for (idx, section) in content.split("\n## ").enumerate() {
                    let trimmed = section.trim();
                    if trimmed.len() < 15 {
                        continue;
                    }
                    let first_line = trimmed.lines().next().unwrap_or("Script Section");
                    let title = format!("Script: {}", first_line.trim_start_matches('#').trim());
                    docs.push((format!("script:{name}#sec{idx}"), title, trimmed.chars().take(600).collect()));
                }
            }
        }
    }
    docs
}

/// Tier 2 Hybrid RAG: fuses Lexical Trigram similarity + 128-dim Hash-Vector Cosine via RRF (`k = 60`)
/// across both OKF v2 entries and the active movie's generated recap scripts.
pub fn retrieve_hybrid_rag_chunks(
    raw_query: &str,
    output_folder: Option<&str>,
    movie_title: Option<&str>,
    top_k: usize,
) -> Vec<RagChunk> {
    let norm_q = normalize_text(raw_query);
    if norm_q.is_empty() {
        return Vec::new();
    }
    let q_grams = extract_trigrams_and_words(&norm_q);
    let q_vec = hash_embed(&norm_q);

    // Build unified corpus: movie scripts + OKF entries
    let mut corpus: Vec<(String, String, String)> =
        load_movie_script_chunks(output_folder, movie_title);

    for okf in cached_okf_entries() {
        corpus.push((
            format!("okf:{}", okf.id),
            okf.title.clone(),
            format!("{} {} {} {}", okf.title, okf.title_my, okf.content, okf.content_my),
        ));
    }

    let mut lex_scores: Vec<(usize, f64)> = Vec::with_capacity(corpus.len());
    let mut vec_scores: Vec<(usize, f64)> = Vec::with_capacity(corpus.len());

    for (idx, (_, _, text)) in corpus.iter().enumerate() {
        let norm_doc = normalize_text(text);
        let d_grams = extract_trigrams_and_words(&norm_doc);
        let lex = trigram_jaccard(&q_grams, &d_grams);
        let d_vec = hash_embed(&norm_doc);
        let cos = cosine_sim(&q_vec, &d_vec);
        if lex > 0.02 || cos > 0.12 {
            lex_scores.push((idx, lex));
            vec_scores.push((idx, cos));
        }
    }

    lex_scores.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
    vec_scores.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));

    let mut rrf_map: HashMap<usize, f64> = HashMap::new();
    for (rank, (idx, score)) in lex_scores.iter().enumerate() {
        if *score > 0.01 {
            *rrf_map.entry(*idx).or_insert(0.0) += 1.0 / (RRF_K + (rank as f64) + 1.0);
        }
    }
    for (rank, (idx, score)) in vec_scores.iter().enumerate() {
        if *score > 0.10 {
            *rrf_map.entry(*idx).or_insert(0.0) += 1.0 / (RRF_K + (rank as f64) + 1.0);
        }
    }

    let mut fused: Vec<(usize, f64)> = rrf_map.into_iter().collect();
    fused.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));

    fused
        .into_iter()
        .take(top_k.clamp(1, 6))
        .map(|(idx, rrf_score)| {
            let (source_id, title, text) = &corpus[idx];
            RagChunk {
                source_id: source_id.clone(),
                title: title.clone(),
                text: text.clone(),
                rrf_score,
            }
        })
        .collect()
}

pub fn cosine_sim_slice(a: &[f64], b: &[f64]) -> f64 {
    let n = a.len().min(b.len());
    if n == 0 {
        return 0.0;
    }
    let mut dot = 0.0;
    let mut na = 0.0;
    let mut nb = 0.0;
    for i in 0..n {
        dot += a[i] * b[i];
        na += a[i] * a[i];
        nb += b[i] * b[i];
    }
    let denom = na.sqrt() * nb.sqrt();
    if denom > 0.0 { dot / denom } else { 0.0 }
}

/// Optional online dense embedding call (`gemini-embedding-001`) with strict 6s timeout.
/// Returns `None` cleanly when offline or key is invalid so callers fall back to 128-dim hash vectors.
pub async fn fetch_gemini_embedding(api_key: &str, text: &str) -> Option<Vec<f64>> {
    let key = api_key.trim();
    if key.len() < 16 || text.trim().is_empty() {
        return None;
    }
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(6))
        .build()
        .ok()?;
    let url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-embedding-001:embedContent";
    let body = serde_json::json!({
        "model": "models/gemini-embedding-001",
        "content": { "parts": [{ "text": text.chars().take(1500).collect::<String>() }] }
    });
    let resp = client
        .post(url)
        .header("x-goog-api-key", key)
        .json(&body)
        .send()
        .await
        .ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let val: serde_json::Value = resp.json().await.ok()?;
    val["embedding"]["values"]
        .as_array()
        .map(|arr| arr.iter().filter_map(serde_json::Value::as_f64).collect())
        .filter(|v: &Vec<f64>| !v.is_empty())
}
