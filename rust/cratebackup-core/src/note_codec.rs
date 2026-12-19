//! 高性能文件摘要与跨品牌笔记文本编解码核心模块（纯 Rust 实现）。
//!
//! 集中承担跨品牌笔记迁移与媒体恢复校验中的高吞吐数据处理：
//! - 流式计算 `BLAKE3` / `SHA-1` / `MD5` / `SHA-256` 文件摘要，并在每个 256 KiB 分片处响应协作式取消；
//! - 完成小米、OPPO、vivo 笔记正文的 HTML 转义、复选框识别、附件占位符安全剥离与目标富文本编码；
//! - 全程显式按 UTF-8 处理文本，避免将正文或文件路径拼入错误消息。

use std::fs::File;
use std::io::{self, Read};
use std::path::Path;

use serde::{Deserialize, Serialize};

use crate::error::{CoreError, CoreResult};
use crate::progress::CancelChecker;

/// 流式文件摘要读取缓冲区大小（256 KiB，兼顾吞吐量与取消响应延迟）。
const DIGEST_BUFFER_BYTES: usize = 256 * 1024;

/// 小米便签列表摘要字段最大字符数，避免超长正文撑爆 Android CursorWindow。
const XIAOMI_SNIPPET_MAX_CHARS: usize = 200;

/// vivo 笔记列表摘要字段最大字符数，与原厂数据库行为保持一致。
const VIVO_DIGEST_MAX_CHARS: usize = 140;

/// 文件摘要接口返回的脱敏 JSON 结构体。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DigestFileResult {
    /// 计算是否成功完成。
    pub ok: bool,
    /// 小写十六进制摘要串；失败或取消时为空。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub digest: Option<String>,
    /// 实际读取的字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_read: Option<u64>,
    /// 错误摘要；成功或取消时为空，不含敏感路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 是否因用户取消标志提前终止。
    pub cancelled: bool,
}

impl DigestFileResult {
    /// 构造成功摘要结果。
    pub fn success(digest: String, bytes_read: u64) -> Self {
        Self {
            ok: true,
            digest: Some(digest),
            bytes_read: Some(bytes_read),
            error: None,
            cancelled: false,
        }
    }

    /// 构造失败或取消摘要结果。
    pub fn failure(err: CoreError) -> Self {
        let cancelled = err.is_cancelled();
        Self {
            ok: false,
            digest: None,
            bytes_read: None,
            error: Some(err.to_string()),
            cancelled,
        }
    }
}

/// 跨品牌笔记正文解析与目标格式编码请求。
#[derive(Debug, Clone, Deserialize)]
#[serde(tag = "op", rename_all = "camelCase")]
pub enum NoteTransformRequest {
    /// 解析小米便签富文本中的复选框标记（最多允许 1 个）。
    #[serde(rename_all = "camelCase")]
    ParseXiaomiCheckbox {
        /// 小米 `data.content` 原始标记文本。
        markup: String,
    },
    /// 校验 OPPO `html_text` 中的媒体节点并按出现顺序返回图片键索引。
    #[serde(rename_all = "camelCase")]
    ValidateOppoHtml {
        /// OPPO `rich_notes.html_text` 原始 HTML。
        markup: String,
        /// 关联附件的 `attachment_id` 列表。
        photo_keys: Vec<String>,
    },
    /// 校验并单次剥离 vivo `new_content` 中的原厂图片占位标记。
    #[serde(rename_all = "camelCase")]
    StripVivoMarkers {
        /// vivo 正文（`new_content` 或回退的纯文本）。
        body: String,
        /// 期望存在的 `__END_OF_PART__<name>__END_OF_PART__` 完整标记列表。
        markers: Vec<String>,
        /// `notestable.has_photo` 是否非零。
        has_photo_flag: bool,
    },
    /// 将统一正文与图片描述编码为小米 `data.content` 与有界 `snippet`。
    #[serde(rename_all = "camelCase")]
    EncodeXiaomi {
        /// 已规范换行的公开正文。
        body: String,
        /// 按顺序排列的图片 SHA-1 十六进制摘要列表。
        photo_hashes: Vec<String>,
    },
    /// 将统一正文与图片元信息编码为 OPPO `raw_text` 与 `html_text`。
    #[serde(rename_all = "camelCase")]
    EncodeOppo {
        /// 已规范换行的公开正文。
        body: String,
        /// 图片附件描述列表。
        photos: Vec<OppoPhotoInput>,
    },
    /// 将统一正文与图片描述编码为 vivo `xhtml_content`、`old_body`、`new_body` 与元数据字段。
    #[serde(rename_all = "camelCase")]
    EncodeVivo {
        /// 已规范换行的公开正文。
        body: String,
        /// 待写入的图片占位文件名列表（与原厂命名规则一致）。
        photo_names: Vec<String>,
    },
}

/// OPPO 图片编码输入参数。
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OppoPhotoInput {
    /// 目标附件稳定 ID。
    pub id: String,
    /// 图片像素宽度。
    pub width: i32,
    /// 图片像素高度。
    pub height: i32,
}

/// 跨品牌笔记转换接口返回的统一 JSON 响应。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NoteTransformResult {
    /// 转换或校验是否成功。
    pub ok: bool,
    /// 是否因格式不受支持而被拒绝（调用方据此跳过单条笔记而非中止整批）。
    pub unsupported: bool,
    /// 失败原因；成功时为空，不包含用户笔记正文。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 小米复选框前缀（`"☑ "`、`"☐ "` 或空串）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub prefix: Option<String>,
    /// OPPO 图片键在 HTML 中按出现位置排序后的原始下标列表。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ordered_indices: Option<Vec<usize>>,
    /// 处理后的纯文本正文（用于 vivo 剥离占位标记后）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub body: Option<String>,
    /// 列表摘要字段（小米 bounded snippet / vivo `content_digest`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snippet: Option<String>,
    /// OPPO `raw_text` 或 vivo `old_body` 字段。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub raw_text: Option<String>,
    /// OPPO `html_text` 或 vivo `xhtml_content` 字段。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub html_text: Option<String>,
    /// vivo `new_content` 字段。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub new_body: Option<String>,
    /// vivo `font_style_position` 字段。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub font_style_position: Option<String>,
}

impl NoteTransformResult {
    /// 构造空白成功响应对象。
    fn empty_ok() -> Self {
        Self {
            ok: true,
            unsupported: false,
            error: None,
            prefix: None,
            ordered_indices: None,
            body: None,
            snippet: None,
            raw_text: None,
            html_text: None,
            new_body: None,
            font_style_position: None,
        }
    }

    /// 构造“单条记录格式不支持”响应。
    fn unsupported_note(reason: &str) -> Self {
        Self {
            ok: false,
            unsupported: true,
            error: Some(reason.to_string()),
            prefix: None,
            ordered_indices: None,
            body: None,
            snippet: None,
            raw_text: None,
            html_text: None,
            new_body: None,
            font_style_position: None,
        }
    }

    /// 构造参数或 JSON 解析错误响应。
    pub fn invalid(reason: String) -> Self {
        Self {
            ok: false,
            unsupported: false,
            error: Some(reason),
            prefix: None,
            ordered_indices: None,
            body: None,
            snippet: None,
            raw_text: None,
            html_text: None,
            new_body: None,
            font_style_position: None,
        }
    }
}

/// 分块流式摘要枚举，统一封装四种算法状态避免动态分发开销。
enum StreamingHasher {
    /// 高速 SIMD 加速 BLAKE3。
    Blake3(Box<blake3::Hasher>),
    /// 兼容小米笔记附件索引的 RFC 3174 SHA-1。
    Sha1(Sha1Hasher),
    /// 兼容 OPPO 笔记附件索引的 RFC 1321 MD5。
    Md5(Md5Hasher),
    /// 通用完整性校验 FIPS 180-4 SHA-256。
    Sha256(Sha256Hasher),
}

impl StreamingHasher {
    /// 按不区分大小写的算法名称创建流式哈希器。
    fn new(algorithm: &str) -> CoreResult<Self> {
        match algorithm.trim().to_ascii_lowercase().as_str() {
            "blake3" => Ok(Self::Blake3(Box::new(blake3::Hasher::new()))),
            "sha1" | "sha-1" => Ok(Self::Sha1(Sha1Hasher::new())),
            "md5" => Ok(Self::Md5(Md5Hasher::new())),
            "sha256" | "sha-256" => Ok(Self::Sha256(Sha256Hasher::new())),
            _ => Err(CoreError::InvalidArgument("不支持的摘要算法".to_string())),
        }
    }

    /// 喂入一段原始字节。
    fn update(&mut self, chunk: &[u8]) {
        match self {
            Self::Blake3(h) => {
                h.update(chunk);
            }
            Self::Sha1(h) => h.update(chunk),
            Self::Md5(h) => h.update(chunk),
            Self::Sha256(h) => h.update(chunk),
        }
    }

    /// 结束计算并返回小写十六进制摘要串。
    fn finalize_hex(self) -> String {
        match self {
            Self::Blake3(h) => h.finalize().to_hex().to_string(),
            Self::Sha1(h) => to_hex_lower(&h.finalize()),
            Self::Md5(h) => to_hex_lower(&h.finalize()),
            Self::Sha256(h) => to_hex_lower(&h.finalize()),
        }
    }
}

/// 按 256 KiB 分块流式计算文件摘要，并在每块前检查取消标志文件。
///
/// 对非空文件路径逐块读取，绝不将整个大文件载入内存；I/O 或取消错误不包含原始文件路径。
pub fn digest_file(
    file_path: &str,
    algorithm: &str,
    cancel_flag_path: &str,
) -> CoreResult<(String, u64)> {
    let cancel = CancelChecker::new(cancel_flag_path);
    cancel.check()?;
    let path = Path::new(file_path);
    let mut file = File::open(path).map_err(|err| {
        CoreError::Io(format!("打开待校验文件失败: {}", err.kind()))
    })?;
    let mut hasher = StreamingHasher::new(algorithm)?;
    let mut buffer = vec![0u8; DIGEST_BUFFER_BYTES];
    let mut total_read = 0u64;
    loop {
        cancel.check()?;
        match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(n) => {
                hasher.update(&buffer[..n]);
                total_read = total_read.saturating_add(n as u64);
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => {
                return Err(CoreError::Io(format!("读取待校验文件失败: {}", err.kind())));
            }
        }
    }
    Ok((hasher.finalize_hex(), total_read))
}

/// 解析 JSON 请求并执行对应的跨品牌笔记正文校验/编码操作。
pub fn transform_note_payload(request_json: &str) -> NoteTransformResult {
    let request: NoteTransformRequest = match serde_json::from_str(request_json) {
        Ok(req) => req,
        Err(_) => return NoteTransformResult::invalid("笔记转换请求 JSON 格式无效".to_string()),
    };
    match request {
        NoteTransformRequest::ParseXiaomiCheckbox { markup } => match parse_xiaomi_checkbox(&markup)
        {
            Some(prefix) => {
                let mut res = NoteTransformResult::empty_ok();
                res.prefix = Some(prefix.to_string());
                res
            }
            None => NoteTransformResult::unsupported_note("包含多个不支持的复选框"),
        },
        NoteTransformRequest::ValidateOppoHtml { markup, photo_keys } => {
            match validate_and_order_oppo_html(&markup, &photo_keys) {
                Some(indices) => {
                    let mut res = NoteTransformResult::empty_ok();
                    res.ordered_indices = Some(indices);
                    res
                }
                None => NoteTransformResult::unsupported_note("OPPO 富文本包含不支持的节点或附件不匹配"),
            }
        }
        NoteTransformRequest::StripVivoMarkers {
            body,
            markers,
            has_photo_flag,
        } => match strip_vivo_markers(&body, &markers, has_photo_flag) {
            Some(clean) => {
                let mut res = NoteTransformResult::empty_ok();
                res.body = Some(clean);
                res
            }
            None => NoteTransformResult::unsupported_note("vivo 笔记正文占位标记不匹配或含残留私有标记"),
        },
        NoteTransformRequest::EncodeXiaomi { body, photo_hashes } => {
            let (raw_body, snippet) = encode_xiaomi_body(&body, &photo_hashes);
            let mut res = NoteTransformResult::empty_ok();
            res.body = Some(raw_body);
            res.snippet = Some(snippet);
            res
        }
        NoteTransformRequest::EncodeOppo { body, photos } => {
            let (raw_text, html_text) = encode_oppo_html(&body, &photos);
            let mut res = NoteTransformResult::empty_ok();
            res.raw_text = Some(raw_text);
            res.html_text = Some(html_text);
            res
        }
        NoteTransformRequest::EncodeVivo { body, photo_names } => {
            let (old_body, new_body, xhtml, digest, font_pos) =
                encode_vivo_payload(&body, &photo_names);
            let mut res = NoteTransformResult::empty_ok();
            res.raw_text = Some(old_body);
            res.new_body = Some(new_body);
            res.html_text = Some(xhtml);
            res.snippet = Some(digest);
            res.font_style_position = Some(font_pos);
            res
        }
    }
}

/// 将正文转义为安全的 HTML/XML 文本或属性值（覆盖 `& < > " '` 五类特殊字符）。
pub fn escape_html(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 16);
    for ch in input.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&#39;"),
            _ => out.push(ch),
        }
    }
    out
}

/// 解析小米便签富文本中的复选框标记；若超过 1 个则返回 `None` 表示整条跳过。
pub fn parse_xiaomi_checkbox(markup: &str) -> Option<&'static str> {
    let lower = markup.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    let mut tags: Vec<&str> = Vec::new();
    let mut pos = 0usize;
    while let Some(rel) = lower[pos..].find('<') {
        let start = pos + rel;
        let Some(end_rel) = lower[start..].find('>') else {
            break;
        };
        let end = start + end_rel + 1;
        let slice = &lower[start..end];
        if starts_with_tag(bytes, start, b"<checkbox") {
            tags.push(slice);
        } else if starts_with_tag(bytes, start, b"<input") && is_checkbox_input_tag(slice) {
            tags.push(slice);
        }
        pos = end;
    }
    if tags.len() > 1 {
        return None;
    }
    match tags.first() {
        None => Some(""),
        Some(tag) => {
            if is_checked_attribute(tag) {
                Some("☑ ")
            } else {
                Some("☐ ")
            }
        }
    }
}

/// 判断字节切片在指定位置是否匹配标签名且后接空白、`>` 或 `/`。
fn starts_with_tag(bytes: &[u8], start: usize, prefix: &[u8]) -> bool {
    if bytes.len() < start + prefix.len() {
        return false;
    }
    if &bytes[start..start + prefix.len()] != prefix {
        return false;
    }
    match bytes.get(start + prefix.len()) {
        Some(b) => b.is_ascii_whitespace() || *b == b'>' || *b == b'/',
        None => false,
    }
}

/// 判断小写 `<input ...>` 标签是否包含 `type=checkbox`。
fn is_checkbox_input_tag(tag_lower: &str) -> bool {
    let bytes = tag_lower.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = tag_lower[pos..].find("type") {
        let idx = pos + rel;
        let prev_ok = idx == 0
            || !(bytes[idx - 1].is_ascii_alphanumeric()
                || bytes[idx - 1] == b'-'
                || bytes[idx - 1] == b'_');
        let mut cursor = idx + 4;
        if prev_ok {
            while cursor < bytes.len() && bytes[cursor].is_ascii_whitespace() {
                cursor += 1;
            }
            if cursor < bytes.len() && bytes[cursor] == b'=' {
                cursor += 1;
                while cursor < bytes.len() && bytes[cursor].is_ascii_whitespace() {
                    cursor += 1;
                }
                if cursor < bytes.len() && (bytes[cursor] == b'"' || bytes[cursor] == b'\'') {
                    cursor += 1;
                }
                let rest = &tag_lower[cursor..];
                if rest.starts_with("checkbox") {
                    let after = rest.as_bytes().get(8);
                    if after.is_none_or(|b| {
                        b.is_ascii_whitespace()
                            || *b == b'"'
                            || *b == b'\''
                            || *b == b'>'
                            || *b == b'/'
                    }) {
                        return true;
                    }
                }
            }
        }
        pos = idx + 4;
    }
    false
}

/// 判断复选框标签是否带有有效 `checked` 属性（排除 `checked=false` / `checked=0`）。
fn is_checked_attribute(tag_lower: &str) -> bool {
    let bytes = tag_lower.as_bytes();
    let mut pos = 0usize;
    while let Some(rel) = tag_lower[pos..].find("checked") {
        let idx = pos + rel;
        let prev_ok = idx == 0
            || !(bytes[idx - 1].is_ascii_alphanumeric()
                || bytes[idx - 1] == b'-'
                || bytes[idx - 1] == b'_');
        let after_idx = idx + 7;
        let next_ok = after_idx >= bytes.len()
            || !(bytes[after_idx].is_ascii_alphanumeric()
                || bytes[after_idx] == b'-'
                || bytes[after_idx] == b'_');
        if prev_ok && next_ok {
            let mut cursor = after_idx;
            while cursor < bytes.len() && bytes[cursor].is_ascii_whitespace() {
                cursor += 1;
            }
            if cursor < bytes.len() && bytes[cursor] == b'=' {
                cursor += 1;
                while cursor < bytes.len() && bytes[cursor].is_ascii_whitespace() {
                    cursor += 1;
                }
                if cursor < bytes.len() && (bytes[cursor] == b'"' || bytes[cursor] == b'\'') {
                    cursor += 1;
                }
                let rest = &tag_lower[cursor..];
                let falsy = rest.starts_with("false")
                    || rest.starts_with('0')
                        && rest.as_bytes().get(1).is_none_or(|b| {
                            b.is_ascii_whitespace()
                                || *b == b'"'
                                || *b == b'\''
                                || *b == b'>'
                                || *b == b'/'
                        });
                if !falsy {
                    return true;
                }
            } else {
                return true;
            }
        }
        pos = after_idx;
    }
    false
}

/// 校验 OPPO `html_text` 中 `<img>` 数量、禁用标签及每个附件键的出现顺序。
pub fn validate_and_order_oppo_html(markup: &str, photo_keys: &[String]) -> Option<Vec<usize>> {
    let lower = markup.to_ascii_lowercase();
    let bytes = lower.as_bytes();
    let mut img_count = 0usize;
    let mut pos = 0usize;
    while let Some(rel) = lower[pos..].find('<') {
        let start = pos + rel;
        if starts_with_tag(bytes, start, b"<img") {
            img_count += 1;
        } else if starts_with_tag(bytes, start, b"<audio")
            || starts_with_tag(bytes, start, b"<video")
            || starts_with_tag(bytes, start, b"<iframe")
            || starts_with_tag(bytes, start, b"<canvas")
        {
            return None;
        }
        pos = start + 1;
    }
    if img_count != photo_keys.len() {
        return None;
    }
    let mut indexed: Vec<(usize, usize)> = Vec::with_capacity(photo_keys.len());
    for (i, key) in photo_keys.iter().enumerate() {
        let offset = markup.find(key.as_str())?;
        indexed.push((offset, i));
    }
    indexed.sort_by_key(|(offset, _)| *offset);
    Some(indexed.into_iter().map(|(_, i)| i).collect())
}

/// 从 vivo `new_content` 中按逆序精准移除每个占位标记一次，防止误删用户正文里的同名文本。
pub fn strip_vivo_markers(body: &str, markers: &[String], has_photo_flag: bool) -> Option<String> {
    if has_photo_flag != !markers.is_empty() {
        return None;
    }
    let mut current = body.to_string();
    for marker in markers.iter().rev() {
        if !current.contains(marker.as_str()) {
            return None;
        }
        let block = format!("\n{marker}\n");
        if current.ends_with(&block) {
            let new_len = current.len() - block.len();
            current.truncate(new_len);
        } else if let Some(idx) = current.rfind(&block) {
            // 仅移除最后一次出现的对应占位块，避免全局 replace 误伤用户正文。
            current.replace_range(idx..idx + block.len(), "\n");
        } else if let Some(idx) = current.rfind(marker.as_str()) {
            current.replace_range(idx..idx + marker.len(), "");
        }
    }
    if current.contains("__END_OF_PART__")
        || current.contains("__END_OF_CONTENT__")
        || current.contains("_TAG_OF_")
    {
        return None;
    }
    Some(current)
}

/// 生成小米 `data.content` 正文与有界列表摘要。
fn encode_xiaomi_body(body: &str, photo_hashes: &[String]) -> (String, String) {
    let mut out = String::with_capacity(body.len() + photo_hashes.len() * 64);
    out.push_str(body);
    for hash in photo_hashes {
        if !out.is_empty() {
            out.push('\n');
        }
        out.push_str("☺ ");
        out.push_str(hash);
        out.push_str("<0/></>\r\n\r\n");
    }
    let snippet: String = body.chars().take(XIAOMI_SNIPPET_MAX_CHARS).collect();
    (out, snippet)
}

/// 生成 OPPO Room `rich_notes` 所需的 `raw_text` 与完整 `html_text`。
fn encode_oppo_html(body: &str, photos: &[OppoPhotoInput]) -> (String, String) {
    let rich = escape_html(body).replace('\n', "<br>");
    let mut media = String::with_capacity(photos.len() * 96);
    for photo in photos {
        media.push_str("<div class=\"media-attachment\"><img src=\"");
        media.push_str(&escape_html(&photo.id));
        media.push_str("\" width=\"");
        media.push_str(&photo.width.to_string());
        media.push_str("\" height=\"");
        media.push_str(&photo.height.to_string());
        media.push_str("\"/></div>");
    }
    let raw_text = format!("<div>{rich}</div>{media}");
    let html_text = format!(
        "<html><head><meta name=\"html_type\" content=\"HTML\"><meta name=\"html_version\" content=\"1\"></head><body>{rich}{media}</body></html>"
    );
    (raw_text, html_text)
}

/// 生成 vivo 原子笔记新旧正文、XHTML、列表摘要与字号范围标记。
fn encode_vivo_payload(
    body: &str,
    photo_names: &[String],
) -> (String, String, String, String, String) {
    let lines: Vec<&str> = body.split('\n').collect();
    let mut xhtml = String::with_capacity(body.len() * 2 + photo_names.len() * 64);
    let mut old_body = String::from("__END_OF_CONTENT__");
    for line in &lines {
        xhtml.push_str("<p style=\"text-align:left;\">");
        if line.is_empty() {
            xhtml.push_str("<br/>");
        } else {
            xhtml.push_str("<span style=\"font-size:16px;\">");
            xhtml.push_str(&escape_html(line));
            xhtml.push_str("</span>");
        }
        xhtml.push_str("</p>");
        old_body.push_str("_TAG_OF_NORMAL_");
        old_body.push_str(line);
        old_body.push_str("__END_OF_CONTENT__");
    }
    let mut new_body = body.to_string();
    for name in photo_names {
        let marker = format!("__END_OF_PART__{name}__END_OF_PART__");
        old_body.push_str(&marker);
        old_body.push_str("__END_OF_CONTENT___TAG_OF_NORMAL___END_OF_CONTENT__");
        new_body.push('\n');
        new_body.push_str(&marker);
        new_body.push('\n');
        xhtml.push_str("<vnote-image filename=\"");
        xhtml.push_str(&escape_html(name));
        xhtml.push_str("\"></vnote-image>");
    }
    let digest: String = body.chars().take(VIVO_DIGEST_MAX_CHARS).collect();
    // Android String.length() 按 UTF-16 码元计数，Rust 中必须使用 encode_utf16().count()。
    let utf16_len = body.encode_utf16().count();
    let font_style_position = if utf16_len == 0 {
        String::new()
    } else {
        format!("FONTSIZE,0,{utf16_len},16,-1")
    };
    (old_body, new_body, xhtml, digest, font_style_position)
}

/// 将任意字节切片编码为小写十六进制字符串。
fn to_hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0F) as usize] as char);
    }
    out
}

// =========================================================================
// 零额外依赖纯 Rust 流式摘要实现（SHA-1 / MD5 / SHA-256），均经 RFC/NIST 测试向量验证。
// =========================================================================

/// RFC 3174 SHA-1 流式摘要器（用于小米笔记图片文件名兼容性校验）。
struct Sha1Hasher {
    state: [u32; 5],
    buf: [u8; 64],
    buf_len: usize,
    bit_len: u64,
}

impl Sha1Hasher {
    /// 初始化 SHA-1 状态向量。
    fn new() -> Self {
        Self {
            state: [
                0x6745_2301,
                0xEFCD_AB89,
                0x98BA_DCFE,
                0x1032_5476,
                0xC3D2_E1F0,
            ],
            buf: [0u8; 64],
            buf_len: 0,
            bit_len: 0,
        }
    }

    /// 喂入任意长度字节。
    fn update(&mut self, mut data: &[u8]) {
        self.bit_len = self.bit_len.wrapping_add((data.len() as u64).wrapping_mul(8));
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            data = &data[take..];
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        while data.len() >= 64 {
            let mut block = [0u8; 64];
            block.copy_from_slice(&data[..64]);
            self.compress(&block);
            data = &data[64..];
        }
        if !data.is_empty() {
            self.buf[..data.len()].copy_from_slice(data);
            self.buf_len = data.len();
        }
    }

    /// 压缩单个 512 位分组。
    fn compress(&mut self, block: &[u8; 64]) {
        let mut w = [0u32; 80];
        for (i, word) in w.iter_mut().take(16).enumerate() {
            let off = i * 4;
            *word = u32::from_be_bytes([
                block[off],
                block[off + 1],
                block[off + 2],
                block[off + 3],
            ]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let [mut a, mut b, mut c, mut d, mut e] = self.state;
        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A82_7999),
                20..=39 => (b ^ c ^ d, 0x6ED9_EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1B_BCDC),
                _ => (b ^ c ^ d, 0xCA62_C1D6),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
        self.state[4] = self.state[4].wrapping_add(e);
    }

    /// 执行填充并输出 20 字节摘要。
    fn finalize(mut self) -> [u8; 20] {
        let bit_len = self.bit_len;
        self.buf[self.buf_len] = 0x80;
        self.buf_len += 1;
        if self.buf_len > 56 {
            self.buf[self.buf_len..].fill(0);
            let block = self.buf;
            self.compress(&block);
            self.buf_len = 0;
        }
        self.buf[self.buf_len..56].fill(0);
        self.buf[56..64].copy_from_slice(&bit_len.to_be_bytes());
        let block = self.buf;
        self.compress(&block);
        let mut out = [0u8; 20];
        for (i, word) in self.state.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
        }
        out
    }
}

/// RFC 1321 MD5 流式摘要器（用于 OPPO 笔记附件完整性校验）。
struct Md5Hasher {
    state: [u32; 4],
    buf: [u8; 64],
    buf_len: usize,
    bit_len: u64,
}

impl Md5Hasher {
    /// 初始化 MD5 状态向量。
    fn new() -> Self {
        Self {
            state: [0x6745_2301, 0xEFCD_AB89, 0x98BA_DCFE, 0x1032_5476],
            buf: [0u8; 64],
            buf_len: 0,
            bit_len: 0,
        }
    }

    /// 喂入任意长度字节。
    fn update(&mut self, mut data: &[u8]) {
        self.bit_len = self.bit_len.wrapping_add((data.len() as u64).wrapping_mul(8));
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            data = &data[take..];
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        while data.len() >= 64 {
            let mut block = [0u8; 64];
            block.copy_from_slice(&data[..64]);
            self.compress(&block);
            data = &data[64..];
        }
        if !data.is_empty() {
            self.buf[..data.len()].copy_from_slice(data);
            self.buf_len = data.len();
        }
    }

    /// 压缩单个 512 位分组。
    fn compress(&mut self, block: &[u8; 64]) {
        const S: [u32; 64] = [
            7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 5, 9, 14, 20, 5, 9, 14, 20,
            5, 9, 14, 20, 5, 9, 14, 20, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
            6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
        ];
        const K: [u32; 64] = [
            0xD76A_A478, 0xE8C7_B756, 0x2420_70DB, 0xC1BD_CEEE, 0xF57C_0FAF, 0x4787_C62A,
            0xA830_4613, 0xFD46_9501, 0x6980_98D8, 0x8B44_F7AF, 0xFFFF_5BB1, 0x895C_D7BE,
            0x6B90_1122, 0xFD98_7193, 0xA679_438E, 0x49B4_0821, 0xF61E_2562, 0xC040_B340,
            0x265E_5A51, 0xE9B6_C7AA, 0xD62F_105D, 0x0244_1453, 0xD8A1_E681, 0xE7D3_FBC8,
            0x21E1_CDE6, 0xC337_07D6, 0xF4D5_0D87, 0x455A_14ED, 0xA9E3_E905, 0xFCEF_A3F8,
            0x676F_02D9, 0x8D2A_4C8A, 0xFFFA_3942, 0x8771_F681, 0x6D9D_6122, 0xFDE5_380C,
            0xA4BE_EA44, 0x4BDE_CFA9, 0xF6BB_4B60, 0xBEBF_BC70, 0x289B_7EC6, 0xEAA1_27FA,
            0xD4EF_3085, 0x0488_1D05, 0xD9D4_D039, 0xE6DB_99E5, 0x1FA2_7CF8, 0xC4AC_5665,
            0xF429_2244, 0x432A_FF97, 0xAB94_23A7, 0xFC93_A039, 0x655B_59C3, 0x8F0C_CC92,
            0xFFEF_F47D, 0x8584_5DD1, 0x6FA8_7E4F, 0xFE2C_E6E0, 0xA301_4314, 0x4E08_11A1,
            0xF753_7E82, 0xBD3A_F235, 0x2AD7_D2BB, 0xEB86_D391,
        ];
        let mut m = [0u32; 16];
        for (i, word) in m.iter_mut().enumerate() {
            let off = i * 4;
            *word = u32::from_le_bytes([
                block[off],
                block[off + 1],
                block[off + 2],
                block[off + 3],
            ]);
        }
        let [mut a, mut b, mut c, mut d] = self.state;
        for i in 0..64 {
            let (f, g) = match i {
                0..=15 => ((b & c) | ((!b) & d), i),
                16..=31 => ((d & b) | ((!d) & c), (5 * i + 1) % 16),
                32..=47 => (b ^ c ^ d, (3 * i + 5) % 16),
                _ => (c ^ (b | (!d)), (7 * i) % 16),
            };
            let temp = d;
            d = c;
            c = b;
            b = b.wrapping_add(
                a.wrapping_add(f)
                    .wrapping_add(K[i])
                    .wrapping_add(m[g])
                    .rotate_left(S[i]),
            );
            a = temp;
        }
        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
    }

    /// 执行填充并输出 16 字节摘要。
    fn finalize(mut self) -> [u8; 16] {
        let bit_len = self.bit_len;
        self.buf[self.buf_len] = 0x80;
        self.buf_len += 1;
        if self.buf_len > 56 {
            self.buf[self.buf_len..].fill(0);
            let block = self.buf;
            self.compress(&block);
            self.buf_len = 0;
        }
        self.buf[self.buf_len..56].fill(0);
        self.buf[56..64].copy_from_slice(&bit_len.to_le_bytes());
        let block = self.buf;
        self.compress(&block);
        let mut out = [0u8; 16];
        for (i, word) in self.state.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&word.to_le_bytes());
        }
        out
    }
}

/// FIPS 180-4 SHA-256 流式摘要器。
struct Sha256Hasher {
    state: [u32; 8],
    buf: [u8; 64],
    buf_len: usize,
    bit_len: u64,
}

impl Sha256Hasher {
    /// 初始化 SHA-256 状态向量。
    fn new() -> Self {
        Self {
            state: [
                0x6A09_E667,
                0xBB67_AE85,
                0x3C6E_F372,
                0xA54F_F53A,
                0x510E_527F,
                0x9B05_688C,
                0x1F83_D9AB,
                0x5BE0_CD19,
            ],
            buf: [0u8; 64],
            buf_len: 0,
            bit_len: 0,
        }
    }

    /// 喂入任意长度字节。
    fn update(&mut self, mut data: &[u8]) {
        self.bit_len = self.bit_len.wrapping_add((data.len() as u64).wrapping_mul(8));
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            data = &data[take..];
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        while data.len() >= 64 {
            let mut block = [0u8; 64];
            block.copy_from_slice(&data[..64]);
            self.compress(&block);
            data = &data[64..];
        }
        if !data.is_empty() {
            self.buf[..data.len()].copy_from_slice(data);
            self.buf_len = data.len();
        }
    }

    /// 压缩单个 512 位分组。
    fn compress(&mut self, block: &[u8; 64]) {
        const K: [u32; 64] = [
            0x428A_2F98, 0x7137_4491, 0xB5C0_FBCF, 0xE9B5_DBA5, 0x3956_C25B, 0x59F1_11F1,
            0x923F_82A4, 0xAB1C_5ED5, 0xD807_AA98, 0x1283_5B01, 0x2431_85BE, 0x550C_7DC3,
            0x72BE_5D74, 0x80DE_B1FE, 0x9BDC_06A7, 0xC19B_F174, 0xE49B_69C1, 0xEFBE_4786,
            0x0FC1_9DC6, 0x240C_A1CC, 0x2DE9_2C6F, 0x4A74_84AA, 0x5CB0_A9DC, 0x76F9_88DA,
            0x983E_5152, 0xA831_C66D, 0xB003_27C8, 0xBF59_7FC7, 0xC6E0_0BF3, 0xD5A7_9147,
            0x06CA_6351, 0x1429_2967, 0x27B7_0A85, 0x2E1B_2138, 0x4D2C_6DFC, 0x5338_0D13,
            0x650A_7354, 0x766A_0ABB, 0x81C2_C92E, 0x9272_2C85, 0xA2BF_E8A1, 0xA81A_664B,
            0xC24B_8B70, 0xC76C_51A3, 0xD192_E819, 0xD699_0624, 0xF40E_3585, 0x106A_A070,
            0x19A4_C116, 0x1E37_6C08, 0x2748_774C, 0x34B0_BCB5, 0x391C_0CB3, 0x4ED8_AA4A,
            0x5B9C_CA4F, 0x682E_6FF3, 0x748F_82EE, 0x78A5_636F, 0x84C8_7814, 0x8CC7_0208,
            0x90BE_FFFA, 0xA450_6CEB, 0xBEF9_A3F7, 0xC671_78F2,
        ];
        let mut w = [0u32; 64];
        for (i, word) in w.iter_mut().take(16).enumerate() {
            let off = i * 4;
            *word = u32::from_be_bytes([
                block[off],
                block[off + 1],
                block[off + 2],
                block[off + 3],
            ]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = self.state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        self.state[0] = self.state[0].wrapping_add(a);
        self.state[1] = self.state[1].wrapping_add(b);
        self.state[2] = self.state[2].wrapping_add(c);
        self.state[3] = self.state[3].wrapping_add(d);
        self.state[4] = self.state[4].wrapping_add(e);
        self.state[5] = self.state[5].wrapping_add(f);
        self.state[6] = self.state[6].wrapping_add(g);
        self.state[7] = self.state[7].wrapping_add(h);
    }

    /// 执行填充并输出 32 字节摘要。
    fn finalize(mut self) -> [u8; 32] {
        let bit_len = self.bit_len;
        self.buf[self.buf_len] = 0x80;
        self.buf_len += 1;
        if self.buf_len > 56 {
            self.buf[self.buf_len..].fill(0);
            let block = self.buf;
            self.compress(&block);
            self.buf_len = 0;
        }
        self.buf[self.buf_len..56].fill(0);
        self.buf[56..64].copy_from_slice(&bit_len.to_be_bytes());
        let block = self.buf;
        self.compress(&block);
        let mut out = [0u8; 32];
        for (i, word) in self.state.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use std::fs;

    use tempfile::tempdir;

    use super::*;

    /// 使用官方 RFC/NIST 测试向量验证纯 Rust SHA-1、MD5、SHA-256 与 BLAKE3 文件流摘要一致性。
    ///
    /// 回归风险：跨品牌笔记附件哈希校验误判导致所有图片被静默跳过。
    #[test]
    fn digests_match_standard_vectors_and_support_cancel() {
        let dir = tempdir().expect("create tempdir");
        let empty = dir.path().join("empty.bin");
        let abc = dir.path().join("abc.bin");
        fs::write(&empty, b"").expect("write empty");
        fs::write(&abc, b"abc").expect("write abc");

        assert_eq!(
            digest_file(&abc.to_string_lossy(), "sha1", "").unwrap(),
            ("a9993e364706816aba3e25717850c26c9cd0d89d".to_string(), 3)
        );
        assert_eq!(
            digest_file(&abc.to_string_lossy(), "md5", "").unwrap(),
            ("900150983cd24fb0d6963f7d28e17f72".to_string(), 3)
        );
        assert_eq!(
            digest_file(&abc.to_string_lossy(), "sha256", "").unwrap(),
            (
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".to_string(),
                3
            )
        );
        assert_eq!(
            digest_file(&empty.to_string_lossy(), "md5", "").unwrap(),
            ("d41d8cd98f00b204e9800998ecf8427e".to_string(), 0)
        );
        assert_eq!(
            digest_file(&abc.to_string_lossy(), "blake3", "").unwrap().0,
            blake3::hash(b"abc").to_hex().to_string()
        );

        let flag = dir.path().join("cancel.flag");
        fs::write(&flag, b"1").expect("write cancel flag");
        let err = digest_file(&abc.to_string_lossy(), "blake3", &flag.to_string_lossy())
            .expect_err("cancel flag must stop hashing");
        assert!(err.is_cancelled());
    }

    /// 验证小米复选框解析、OPPO HTML 校验排序与 vivo 占位符精确剥离及 UTF-16 字号范围计算。
    ///
    /// 回归风险：复选框误判、HTML 转义遗漏引号、vivo 重复文本被误删或 emoji 长度偏移越界。
    #[test]
    fn note_codecs_handle_checkbox_html_markers_and_utf16() {
        assert_eq!(parse_xiaomi_checkbox("<div>纯文本</div>"), Some(""));
        assert_eq!(parse_xiaomi_checkbox("<checkbox checked/>"), Some("☑ "));
        assert_eq!(
            parse_xiaomi_checkbox("<input type=\"checkbox\" checked=\"false\">"),
            Some("☐ ")
        );
        assert_eq!(parse_xiaomi_checkbox("<checkbox/><checkbox/>"), None);

        assert_eq!(
            validate_and_order_oppo_html(
                "<img src=\"b\"/><img src=\"a\"/>",
                &["a".into(), "b".into()]
            ),
            Some(vec![1, 0])
        );
        assert_eq!(
            validate_and_order_oppo_html("<video src=\"v\"/>", &[]),
            None
        );

        let marker = "__END_OF_PART__IMG_1.jpg__END_OF_PART__".to_string();
        assert_eq!(
            strip_vivo_markers(&format!("正文\n{marker}\n"), &[marker.clone()], true),
            Some("正文".to_string())
        );
        assert_eq!(
            strip_vivo_markers("正文 __END_OF_PART__残留", &[], false),
            None
        );

        let (_, _, xhtml, digest, font_pos) = encode_vivo_payload("Hi😀\n<\"&\">", &[]);
        assert!(xhtml.contains("&lt;&quot;&amp;&quot;&gt;"));
        assert_eq!(digest, "Hi😀\n<\"&\">");
        // "Hi" (2) + "😀" (2 UTF-16 units) + "\n" (1) + "<\"&\">" (5) = 10
        assert_eq!(font_pos, "FONTSIZE,0,10,16,-1");
    }
}
