//! File-name derivation: RFC 6266 / RFC 5987 `Content-Disposition`, URL fallback and sanitising.

use percent_encoding::percent_decode;
use url::Url;

const MAX_NAME_BYTES: usize = 200;

/// Picks the best file name: `filename*` > `filename` > last path segment of `final_url`.
/// Adds an extension from `mime` when the chosen name has none. Never returns an empty string.
pub fn derive_file_name(
    content_disposition: Option<&[u8]>,
    final_url: &Url,
    mime: Option<&str>,
) -> String {
    let from_header = content_disposition.and_then(content_disposition_filename);
    let raw = from_header.or_else(|| url_file_name(final_url));
    let mut name = sanitize(raw.as_deref().unwrap_or(""));
    if !has_extension(&name)
        && let Some(ext) = mime.and_then(extension_for_mime)
    {
        name = sanitize(&format!("{name}.{ext}"));
    }
    name
}

/// Extracts the file name from a raw `Content-Disposition` header value.
pub fn content_disposition_filename(value: &[u8]) -> Option<String> {
    let text = decode_header_bytes(value);
    let mut plain: Option<String> = None;
    let mut extended: Option<String> = None;
    for (key, val) in parse_params(&text) {
        match key.to_ascii_lowercase().as_str() {
            "filename*" => {
                if extended.is_none() {
                    extended = decode_ext_value(&val);
                }
            }
            "filename" if plain.is_none() && !val.trim().is_empty() => {
                plain = Some(maybe_percent_decoded(&val));
            }
            _ => {}
        }
    }
    extended.filter(|s| !s.trim().is_empty()).or(plain)
}

/// Last non-empty path segment of the URL, percent-decoded.
pub fn url_file_name(url: &Url) -> Option<String> {
    let segment = url.path_segments()?.rev().find(|s| !s.is_empty())?;
    let decoded = percent_decode(segment.as_bytes())
        .decode_utf8_lossy()
        .into_owned();
    (!decoded.trim().is_empty()).then_some(decoded)
}

/// Strips directory components, path separators and control characters, trims dots/spaces and caps the
/// length at 200 bytes while keeping the extension. Returns `"download"` for names that end up empty.
pub fn sanitize(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or("");
    let mut out: String = base
        .chars()
        .map(|c| match c {
            ':' | '*' | '?' | '"' | '<' | '>' | '|' => '_',
            c if c.is_control() => '_',
            c => c,
        })
        .collect();
    out = out.trim().trim_matches('.').trim().to_string();
    if out.len() > MAX_NAME_BYTES {
        out = truncate_keep_extension(&out, MAX_NAME_BYTES);
    }
    if out.is_empty() {
        "download".to_string()
    } else {
        out
    }
}

fn truncate_keep_extension(name: &str, max: usize) -> String {
    let (stem, ext) = match name.rfind('.') {
        Some(i) if name.len() - i <= 12 && i > 0 => (&name[..i], &name[i..]),
        _ => (name, ""),
    };
    let budget = max.saturating_sub(ext.len());
    let mut cut = budget.min(stem.len());
    while cut > 0 && !stem.is_char_boundary(cut) {
        cut -= 1;
    }
    format!("{}{}", stem[..cut].trim_end(), ext)
}

fn has_extension(name: &str) -> bool {
    match name.rfind('.') {
        Some(i) if i > 0 => {
            let ext = &name[i + 1..];
            (1..=8).contains(&ext.len()) && ext.chars().all(|c| c.is_ascii_alphanumeric())
        }
        _ => false,
    }
}

/// Header bytes are nominally ISO-8859-1 but many servers send raw UTF-8.
fn decode_header_bytes(value: &[u8]) -> String {
    match std::str::from_utf8(value) {
        Ok(s) => s.to_string(),
        Err(_) => value.iter().map(|&b| b as char).collect(),
    }
}

/// Some servers percent-encode the plain `filename` parameter; decode it only when that yields valid UTF-8.
fn maybe_percent_decoded(value: &str) -> String {
    if !value.contains('%') {
        return value.to_string();
    }
    let bytes: Vec<u8> = percent_decode(value.as_bytes()).collect();
    match String::from_utf8(bytes) {
        Ok(decoded) if decoded != value && !decoded.contains('\u{fffd}') => decoded,
        _ => value.to_string(),
    }
}

/// RFC 5987 `charset'language'percent-encoded`.
fn decode_ext_value(value: &str) -> Option<String> {
    let mut parts = value.splitn(3, '\'');
    let charset = parts.next()?.trim().to_ascii_lowercase();
    let _language = parts.next()?;
    let encoded = parts.next()?;
    let bytes: Vec<u8> = percent_decode(encoded.as_bytes()).collect();
    match charset.as_str() {
        "utf-8" | "utf8" | "" => String::from_utf8(bytes).ok(),
        "iso-8859-1" | "latin1" | "us-ascii" => Some(bytes.iter().map(|&b| b as char).collect()),
        _ => String::from_utf8(bytes).ok(),
    }
}

/// Splits `type; k=v; k2="quoted; \"value\""` into parameters (the disposition type itself is skipped).
fn parse_params(text: &str) -> Vec<(String, String)> {
    let mut params = Vec::new();
    let chars: Vec<char> = text.chars().collect();
    let mut i = 0;
    // Skip the disposition type.
    while i < chars.len() && chars[i] != ';' {
        i += 1;
    }
    while i < chars.len() {
        // at ';'
        i += 1;
        while i < chars.len() && chars[i].is_whitespace() {
            i += 1;
        }
        let key_start = i;
        while i < chars.len() && chars[i] != '=' && chars[i] != ';' {
            i += 1;
        }
        let key: String = chars[key_start..i]
            .iter()
            .collect::<String>()
            .trim()
            .to_string();
        if i >= chars.len() || chars[i] == ';' {
            continue;
        }
        i += 1; // '='
        while i < chars.len() && chars[i].is_whitespace() {
            i += 1;
        }
        let mut value = String::new();
        if i < chars.len() && chars[i] == '"' {
            i += 1;
            while i < chars.len() && chars[i] != '"' {
                if chars[i] == '\\' && i + 1 < chars.len() {
                    i += 1;
                }
                value.push(chars[i]);
                i += 1;
            }
            // closing quote
            i += 1;
            while i < chars.len() && chars[i] != ';' {
                i += 1;
            }
        } else {
            let start = i;
            while i < chars.len() && chars[i] != ';' {
                i += 1;
            }
            value = chars[start..i]
                .iter()
                .collect::<String>()
                .trim()
                .to_string();
        }
        if !key.is_empty() {
            params.push((key, value));
        }
    }
    params
}

/// Extension for common MIME types, used when neither the header nor the URL carries one.
pub fn extension_for_mime(mime: &str) -> Option<&'static str> {
    let essence = mime
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    Some(match essence.as_str() {
        "application/pdf" => "pdf",
        "application/zip" | "application/x-zip-compressed" => "zip",
        "application/x-7z-compressed" => "7z",
        "application/vnd.rar" | "application/x-rar-compressed" => "rar",
        "application/gzip" | "application/x-gzip" => "gz",
        "application/x-tar" => "tar",
        "application/x-xz" => "xz",
        "application/zstd" => "zst",
        "application/vnd.android.package-archive" => "apk",
        "application/x-bittorrent" => "torrent",
        "application/json" => "json",
        "application/epub+zip" => "epub",
        "application/x-iso9660-image" => "iso",
        "application/msword" => "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" => "docx",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" => "xlsx",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" => "pptx",
        "text/plain" => "txt",
        "text/html" => "html",
        "text/csv" => "csv",
        "image/jpeg" => "jpg",
        "image/png" => "png",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "image/avif" => "avif",
        "image/heic" => "heic",
        "image/svg+xml" => "svg",
        "video/mp4" => "mp4",
        "video/webm" => "webm",
        "video/x-matroska" => "mkv",
        "video/quicktime" => "mov",
        "video/mp2t" => "ts",
        "audio/mpeg" => "mp3",
        "audio/mp4" | "audio/x-m4a" => "m4a",
        "audio/aac" => "aac",
        "audio/ogg" => "ogg",
        "audio/opus" => "opus",
        "audio/flac" | "audio/x-flac" => "flac",
        "audio/wav" | "audio/x-wav" => "wav",
        _ => return None,
    })
}

/// `stem.mp4` for a stream whose final remuxed output is MP4.
pub fn stream_output_name(raw: &str) -> String {
    let clean = sanitize(raw);
    let stem = match clean.rfind('.') {
        Some(i) if i > 0 => &clean[..i],
        _ => clean.as_str(),
    };
    sanitize(&format!("{stem}.mp4"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn url(s: &str) -> Url {
        Url::parse(s).unwrap()
    }

    #[test]
    fn file_name_table() {
        let u = url("https://cdn.example.com/files/archive%20v2.tar.gz?token=abc");
        type Case<'a> = (Option<&'a [u8]>, &'a str, Option<&'a str>, &'a str);
        let cases: &[Case] = &[
            (None, "https://cdn.example.com/files/archive%20v2.tar.gz?token=abc", None, "archive v2.tar.gz"),
            (Some(b"attachment; filename=\"report.pdf\""), "https://x.test/dl", None, "report.pdf"),
            (Some(b"attachment; filename=plain.bin"), "https://x.test/dl", None, "plain.bin"),
            (
                Some(b"attachment; filename=\"fallback.zip\"; filename*=UTF-8''%E4%B8%AD%E6%96%87.zip"),
                "https://x.test/dl",
                None,
                "中文.zip",
            ),
            (
                Some(b"attachment; filename*=UTF-8''na%C3%AFve%20file.txt; filename=\"naive.txt\""),
                "https://x.test/dl",
                None,
                "naïve file.txt",
            ),
            (Some(b"attachment; filename*=iso-8859-1'en'%A3%20rates.txt"), "https://x.test/dl", None, "£ rates.txt"),
            (Some(b"attachment; filename=\"..\\\\..\\\\evil.exe\""), "https://x.test/dl", None, "evil.exe"),
            (Some(b"attachment; filename=\"../../etc/passwd\""), "https://x.test/dl", None, "passwd"),
            (Some(b"attachment; filename=\"a:b*c?.txt\""), "https://x.test/dl", None, "a_b_c_.txt"),
            (Some(b"attachment; filename=\"%E6%96%87%E4%BB%B6.mp4\""), "https://x.test/dl", None, "文件.mp4"),
            (Some(b"attachment; filename=\"100% real.txt\""), "https://x.test/dl", None, "100% real.txt"),
            (Some(b"attachment; filename=\"quoted \\\"name\\\".txt\""), "https://x.test/dl", None, "quoted _name_.txt"),
            (Some("attachment; filename=\"原始.txt\"".as_bytes()), "https://x.test/dl", None, "原始.txt"),
            (Some(b"inline"), "https://x.test/path/video.mp4", None, "video.mp4"),
            (Some(b"attachment; filename=\"\""), "https://x.test/path/song.mp3", None, "song.mp3"),
            (None, "https://x.test/", None, "download"),
            (None, "https://x.test/", Some("application/pdf"), "download.pdf"),
            (None, "https://x.test/get", Some("application/zip; charset=binary"), "get.zip"),
            (None, "https://x.test/dir/", None, "dir"),
            (Some(b"attachment; filename=\" .hidden. \""), "https://x.test/dl", None, "hidden"),
            (Some(b"attachment; filename=\"tab\there.txt\""), "https://x.test/dl", None, "tab_here.txt"),
        ];
        let _ = u;
        for (header, link, mime, expected) in cases {
            let got = derive_file_name(*header, &url(link), *mime);
            assert_eq!(
                &got,
                expected,
                "header={:?} url={link}",
                header.map(String::from_utf8_lossy)
            );
        }
    }

    #[test]
    fn long_names_keep_extension() {
        let long = format!("{}.mkv", "x".repeat(400));
        let s = sanitize(&long);
        assert!(s.len() <= MAX_NAME_BYTES);
        assert!(s.ends_with(".mkv"));
        let cjk = format!("{}.zip", "字".repeat(150));
        let s = sanitize(&cjk);
        assert!(s.len() <= MAX_NAME_BYTES && s.ends_with(".zip"));
    }

    #[test]
    fn stream_names() {
        assert_eq!(stream_output_name("master.m3u8"), "master.mp4");
        assert_eq!(stream_output_name("manifest"), "manifest.mp4");
    }
}
