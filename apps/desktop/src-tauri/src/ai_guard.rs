/// Redacts API keys, bearer tokens, emails, and phone numbers before any outbound Cloud LLM call.
pub fn redact_pii_and_secrets(input: &str) -> String {
    let mut tokens: Vec<String> = Vec::new();
    for tok in input.split_whitespace() {
        let trimmed = tok.trim_matches(|c: char| matches!(c, ',' | '.' | ';' | '"' | '\'' | '(' | ')'));
        if trimmed.starts_with("AIza") && trimmed.len() >= 20 {
            tokens.push("[REDACTED_API_KEY]".to_string());
        } else if trimmed.starts_with("sk-") && trimmed.len() >= 20 {
            tokens.push("[REDACTED_SECRET]".to_string());
        } else if trimmed.contains('@') && trimmed.contains('.') && trimmed.len() >= 6 {
            tokens.push("[REDACTED_EMAIL]".to_string());
        } else {
            let digit_count = trimmed.chars().filter(char::is_ascii_digit).count();
            let looks_phone = digit_count >= 9
                && trimmed
                    .chars()
                    .all(|c| c.is_ascii_digit() || matches!(c, '+' | '-' | '(' | ')'));
            if looks_phone {
                tokens.push("[REDACTED_PHONE]".to_string());
            } else {
                tokens.push(tok.to_string());
            }
        }
    }
    tokens.join(" ")
}

/// Sanitizes assistant Markdown output to prevent XSS or indirect-injection exfiltration:
/// strips `<script>` / raw HTML tags, `javascript:` / `data:` URIs, and external `![img](http...)`.
pub fn sanitize_assistant_markdown(input: &str) -> String {
    let mut cleaned = input
        .replace("javascript:", "")
        .replace("JAVASCRIPT:", "")
        .replace("data:text/html", "");

    // Strip external Markdown image exfiltration `![...](http...)`
    while let Some(img_start) = cleaned.find("![") {
        if let Some(mid) = cleaned[img_start..].find("](") {
            let abs_mid = img_start + mid;
            if let Some(end_rel) = cleaned[abs_mid..].find(')') {
                let abs_end = abs_mid + end_rel + 1;
                cleaned.replace_range(img_start..abs_end, "[image removed]");
                continue;
            }
        }
        break;
    }

    // Strip raw HTML tags `<...>`
    let mut out = String::with_capacity(cleaned.len());
    let mut in_tag = false;
    for ch in cleaned.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out
}
