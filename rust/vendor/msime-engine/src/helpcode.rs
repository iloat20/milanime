//! Helpcode (auxiliary code) tables and matching (schemes-lang.md §2, `R/common/helpcode_utils.*`). A keymap maps one character to its 1-2 lowercase code letters. Quanpin and shuangpin filter or reorder with it, and the session and host facade annotate candidates with it.

use std::collections::HashMap;
use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use crate::assets::{CUSTOM_HELPCODE_DIRECTORY, CUSTOM_HELPCODE_PREFIX, HELPCODES};
use crate::diagnostics::UNKNOWN_HELPCODE_SCHEMA;
use crate::error::{EngineError, Result};
use crate::text::{count_han_chars, first_han_char, last_han_char};
use crate::types::WordItem;

/// The shipped tables are below 150 KiB; leave room for larger compatible tables without
/// allowing a user supplied file to make a session allocate without bound.
const MAX_HELPCODE_BYTES: u64 = 1024 * 1024;

/// A helpcode table: the code letters (one or two, lowercase) of each character, which the session uses to filter and order candidates and to annotate them. Read one from a resource directory with [`load_helpcode_keymap`], from a file's bytes with [`HelpcodeKeymap::from_table_bytes`], or build one with [`HelpcodeKeymap::from_codes`]; a session takes it through `SessionOptions::helpcode_table` or `Session::set_helpcode_table`.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct HelpcodeKeymap {
    codes: HashMap<String, String>,
}

/// Loaded once per session (and per schema change) and shared by every provider.
pub type SharedKeymap = Arc<HelpcodeKeymap>;

impl HelpcodeKeymap {
    /// A table from character to code letters as given; the caller has already applied the file rules of [`load_helpcode_keymap`].
    pub fn from_codes(codes: HashMap<String, String>) -> Self {
        Self { codes }
    }

    /// 从码表文件的字节解析，规则与 [`load_helpcode_keymap`] 读文件时相同；给没有文件系统的宿主（网页引擎）用。超过 1 MiB 的表返回 None，与读文件时的上限一致。
    pub fn from_table_bytes(bytes: &[u8]) -> Option<Self> {
        if bytes.len() as u64 > MAX_HELPCODE_BYTES {
            return None;
        }
        Some(Self::from_codes(parse_helpcode_table(bytes)))
    }

    /// The code letters of one character, lowercase.
    pub fn code(&self, character: &str) -> Option<&str> {
        self.codes.get(character).map(String::as_str)
    }

    /// Table size, only asserted by the loader tests here and in host/tests.rs.
    #[cfg(test)]
    pub(crate) fn len(&self) -> usize {
        self.codes.len()
    }

    /// A built-in table that is missing from the resources loads as an empty map rather than failing.
    pub(crate) fn is_empty(&self) -> bool {
        self.codes.is_empty()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SingleHelpcodeMatch {
    None,
    First,
    Last,
    Both,
}

/// The stem of a `custom/<stem>` schema, or `None` when the stem is empty or could name a file outside the custom directory (helpcode_utils.cpp:26-36).
fn custom_schema_stem(schema: &str) -> Option<&str> {
    let stem = schema.strip_prefix(CUSTOM_HELPCODE_PREFIX)?;
    if stem.is_empty()
        || stem.starts_with('.')
        || stem.contains(['/', '\\', ':', '*', '?', '"', '<', '>', '|'])
        || stem.bytes().any(|byte| byte < 0x20)
    {
        return None;
    }
    Some(stem)
}

fn built_in_helpcode_file(schema: &str) -> Option<&'static str> {
    HELPCODES
        .iter()
        .find(|(name, _)| *name == schema)
        .map(|(_, file)| *file)
}

/// A built-in schema name, or `custom/<stem>` with a stem that cannot escape the custom directory (helpcode_utils.cpp:26-41). The file's existence is checked by `load_helpcode_keymap`, not here.
pub fn is_supported_helpcode_schema(schema: &str) -> bool {
    built_in_helpcode_file(schema).is_some() || custom_schema_stem(schema).is_some()
}

/// 查找资源目录里的方案文件，不支持的名称返回 `UNKNOWN_HELPCODE_SCHEMA`。
/// 自定义主干由 `custom_schema_stem` 限定为单个路径成分；优先小写 `.txt`，再按扩展名字典序尝试普通文件。
/// 文件均缺失时仍返回小写路径，交给加载器按原规则处理。
pub fn helpcode_path(resources: &Path, schema: &str) -> Result<PathBuf> {
    if let Some(file) = built_in_helpcode_file(schema) {
        return Ok(resources.join(file));
    }
    match custom_schema_stem(schema) {
        Some(stem) => {
            let mut filename = String::with_capacity(stem.len() + ".txt".len());
            filename.push_str(stem);
            filename.push_str(".txt");
            let mut path = resources.join(CUSTOM_HELPCODE_DIRECTORY).join(filename);
            for extension in ["txt", "TXT", "TXt", "TxT", "Txt", "tXT", "tXt", "txT"] {
                path.set_extension(extension);
                if std::fs::symlink_metadata(&path)
                    .is_ok_and(|metadata| metadata.file_type().is_file())
                {
                    return Ok(path);
                }
            }
            path.set_extension("txt");
            Ok(path)
        }
        None => Err(EngineError::invalid(UNKNOWN_HELPCODE_SCHEMA)),
    }
}

/// Parse a helpcode table (helpcode_utils.cpp:54-88): BOM and `\r` stripped, `#` lines skipped, `left=right` with the first up-to-two `a-z` letters of `right`, later lines overwrite. A missing custom file fails with `UNKNOWN_HELPCODE_SCHEMA`.
pub fn load_helpcode_keymap(resources: &Path, schema: &str) -> Result<HelpcodeKeymap> {
    let path = helpcode_path(resources, schema)?;
    let built_in = built_in_helpcode_file(schema).is_some();
    if !built_in {
        let Some(directory) = path.parent() else {
            return Err(EngineError::invalid(UNKNOWN_HELPCODE_SCHEMA));
        };
        let directory_is_real = std::fs::symlink_metadata(directory)
            .map(|metadata| metadata.file_type().is_dir())
            .unwrap_or(false);
        let file_is_real = std::fs::symlink_metadata(&path)
            .map(|metadata| metadata.file_type().is_file())
            .unwrap_or(false);
        if !directory_is_real || !file_is_real {
            return Err(EngineError::invalid(UNKNOWN_HELPCODE_SCHEMA));
        }
    } else if let Ok(metadata) = std::fs::symlink_metadata(&path) {
        // Resource files are shipped assets; a link here must not make the
        // engine read outside the verified resource generation.
        if !metadata.file_type().is_file() {
            return Ok(HelpcodeKeymap::default());
        }
    }
    let bytes = match crate::paths::open_file_no_follow(&path) {
        Ok(file) => match read_helpcode_file(file) {
            Some(bytes) => bytes,
            None => return Ok(HelpcodeKeymap::default()),
        },
        // The C++ reads the table through an `ifstream` that is never checked (helpcode_utils.cpp:57-67), so any open or read failure (a resource tree without the built-in file, which fixtures and hosts rely on for the default `lantian` schema, a directory in its place, no permission, a Windows sharing violation on a custom table being edited, an I/O error) gives an empty table and the session is still created.
        Err(_) => return Ok(HelpcodeKeymap::default()),
    };
    Ok(HelpcodeKeymap::from_codes(parse_helpcode_table(&bytes)))
}

/// 按 `schema` 读表，`custom/<stem>` 先在用户目录 `user_root` 下找：`user_root/helpcodes/custom` 里有这张表（扩展名大小写规则同 `helpcode_path`）就读它，没有时再读资源目录里的那份。宿主把状态根交给 `user_root`：资源目录是安装包或词库代次，升级和在线词库更新都会换掉它，用户自己放的表只有在状态根下才跟得过去。内置方案只读 `resources`，`user_root` 不是绝对路径时当作没有。
pub fn load_helpcode_keymap_in(
    resources: &Path,
    schema: &str,
    user_root: Option<&Path>,
) -> Result<HelpcodeKeymap> {
    if custom_schema_stem(schema).is_some() {
        if let Some(user_root) = user_root.filter(|path| path.is_absolute()) {
            if let Ok(keymap) = load_helpcode_keymap(user_root, schema) {
                return Ok(keymap);
            }
        }
    }
    load_helpcode_keymap(resources, schema)
}

/// 主资源确实缺少内置表时，读取宿主指定的随包副本；已有表和自定义表不回退。自定义表先读用户目录，见 [`load_helpcode_keymap_in`]。
pub(crate) fn load_helpcode_keymap_with_fallback(
    resources: &Path,
    schema: &str,
    fallback_resources: Option<&Path>,
    user_root: Option<&Path>,
) -> Result<HelpcodeKeymap> {
    if built_in_helpcode_file(schema).is_some() {
        let path = helpcode_path(resources, schema)?;
        if std::fs::symlink_metadata(path)
            .is_err_and(|error| error.kind() == std::io::ErrorKind::NotFound)
        {
            if let Some(fallback) = fallback_resources.filter(|path| path.is_absolute()) {
                return load_helpcode_keymap(fallback, schema);
            }
        }
    }
    load_helpcode_keymap_in(resources, schema, user_root)
}

fn read_helpcode_file(file: File) -> Option<Vec<u8>> {
    let size = file.metadata().ok()?.len();
    if size > MAX_HELPCODE_BYTES {
        return None;
    }
    let mut bytes = Vec::with_capacity(usize::try_from(size).ok()?);
    // Bound the read again in case the file grows after the metadata check.
    if file
        .take(MAX_HELPCODE_BYTES + 1)
        .read_to_end(&mut bytes)
        .is_err()
        || bytes.len() as u64 > MAX_HELPCODE_BYTES
    {
        return None;
    }
    Some(bytes)
}

fn parse_helpcode_table(bytes: &[u8]) -> HashMap<String, String> {
    let mut lines: Vec<&[u8]> = bytes.split(|&byte| byte == b'\n').collect();
    // `getline` yields no final empty line after a trailing newline.
    if lines.last().is_some_and(|line| line.is_empty()) {
        lines.pop();
    }
    let mut codes = HashMap::with_capacity(lines.len());
    for (number, mut line) in lines.into_iter().enumerate() {
        if number == 0 {
            line = line.strip_prefix(b"\xEF\xBB\xBF").unwrap_or(line);
        }
        line = line.strip_suffix(b"\r").unwrap_or(line);
        if line.first() == Some(&b'#') {
            continue;
        }
        let Some(position) = line.iter().position(|&byte| byte == b'=') else {
            continue;
        };
        if position == 0 {
            continue;
        }
        // The code is the next one or two bytes, so a longer code is cut to two letters and anything not `a-z` rejects the line.
        let right = &line[position + 1..];
        let code = &right[..right.len().min(2)];
        if code.is_empty() || !code.iter().all(u8::is_ascii_lowercase) {
            continue;
        }
        // A key that is not UTF-8 could never equal a candidate word, so dropping it changes no lookup.
        let Ok(key) = std::str::from_utf8(&line[..position]) else {
            continue;
        };
        codes.insert(key.to_owned(), String::from_utf8_lossy(code).into_owned());
    }
    codes
}

/// The annotation shown beside a candidate: a single character's full code, or the first letters of the first and last Han characters' codes; wrapped in parentheses; uppercase entirely when `uppercase_all`, else only the second letter (helpcode_utils.cpp:189-241). Empty when a code is missing.
pub fn compute_helpcodes(word: &str, uppercase_all: bool, keymap: &HelpcodeKeymap) -> String {
    let single = count_han_chars(word) == 1;
    let (first, last) = if single {
        (keymap.code(word), None)
    } else {
        let (Some(first), Some(last)) = (
            keymap.code(first_han_char(word)),
            keymap.code(last_han_char(word)),
        ) else {
            return String::new();
        };
        (Some(first), Some(last))
    };
    let Some(first) = first else {
        return String::new();
    };
    if first.is_empty() {
        return String::new();
    }
    let capacity = if single { first.len() + 2 } else { 4 };
    let mut result = String::with_capacity(capacity);
    result.push('(');
    if single {
        for (index, character) in first.chars().enumerate() {
            result.push(if uppercase_all || index == 1 {
                character.to_ascii_uppercase()
            } else {
                character
            });
        }
    } else {
        let character = first.chars().next().expect("helpcode is non-empty");
        result.push(if uppercase_all {
            character.to_ascii_uppercase()
        } else {
            character
        });
        let last = last.expect("multi-character helpcode has a last code");
        let character = last.chars().next().expect("helpcode is non-empty");
        result.push(character.to_ascii_uppercase());
    }
    result.push(')');
    result
}

/// Longer than one letter, not double mode, last letter uppercase.
pub fn is_quanpin_single_help_mode(pinyin_with_cases: &str) -> bool {
    pinyin_with_cases.len() > 1
        && !is_quanpin_double_help_mode(pinyin_with_cases)
        && pinyin_with_cases
            .as_bytes()
            .last()
            .is_some_and(u8::is_ascii_uppercase)
}

/// Longer than two letters and the last two uppercase.
pub fn is_quanpin_double_help_mode(pinyin_with_cases: &str) -> bool {
    let bytes = pinyin_with_cases.as_bytes();
    bytes.len() > 2 && bytes[bytes.len() - 2..].iter().all(u8::is_ascii_uppercase)
}

/// 一个词参与辅助码匹配的两个字母：单字是它的码的第一、二位，词语是首字、尾字各自的码的首位。`pair` 说两位都在、能当两码整体比：单字的码正好两位，词语首尾字都有码。一码、两码的匹配都从这里取，按多个候选字母匹配时（网格辅助码的整组）每个词只查一次码表。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct HelpcodeEnds {
    pub(crate) first: Option<u8>,
    pub(crate) last: Option<u8>,
    pub(crate) pair: bool,
}

pub(crate) fn helpcode_ends(word: &str, keymap: &HelpcodeKeymap) -> HelpcodeEnds {
    if word.is_empty() {
        return HelpcodeEnds::default();
    }
    if count_han_chars(word) == 1 {
        let Some(code) = keymap.code(word).map(str::as_bytes) else {
            return HelpcodeEnds::default();
        };
        return HelpcodeEnds {
            first: code.first().copied(),
            last: code.get(1).copied(),
            pair: code.len() == 2,
        };
    }
    let initial = |character: &str| {
        keymap
            .code(character)
            .and_then(|code| code.as_bytes().first().copied())
    };
    let (first, last) = (initial(first_han_char(word)), initial(last_han_char(word)));
    HelpcodeEnds {
        first,
        last,
        pair: first.is_some() && last.is_some(),
    }
}

pub fn match_single_helpcode(
    word: &str,
    help_code: &str,
    keymap: &HelpcodeKeymap,
) -> SingleHelpcodeMatch {
    if help_code.len() != 1 {
        return SingleHelpcodeMatch::None;
    }
    let letter = Some(help_code.as_bytes()[0]);
    let ends = helpcode_ends(word, keymap);
    match (ends.first == letter, ends.last == letter) {
        (true, true) => SingleHelpcodeMatch::Both,
        (true, false) => SingleHelpcodeMatch::First,
        (false, true) => SingleHelpcodeMatch::Last,
        (false, false) => SingleHelpcodeMatch::None,
    }
}

pub fn matches_double_helpcodes(word: &str, help_codes: &str, keymap: &HelpcodeKeymap) -> bool {
    if help_codes.len() != 2 {
        return false;
    }
    let expected = help_codes.as_bytes();
    let ends = helpcode_ends(word, keymap);
    ends.pair && ends.first == Some(expected[0]) && ends.last == Some(expected[1])
}

/// First and Both matches, then Last, then the rest, each stable; unchanged unless `help_code` is one letter.
pub fn reorder_candidates_with_single_helpcode(
    mut candidates: Vec<WordItem>,
    help_code: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    if help_code.len() != 1 {
        return candidates;
    }

    let is_match = |candidate: &WordItem| {
        !matches!(
            match_single_helpcode(&candidate.word, help_code, keymap),
            SingleHelpcodeMatch::None
        )
    };
    let demote_first =
        candidates.first().is_some_and(is_match) && candidates.iter().skip(1).any(is_match);
    if demote_first {
        let first = candidates.remove(0);
        let matched_count = candidates
            .iter()
            .filter(|candidate| is_match(candidate))
            .count();
        let mut reordered =
            reorder_candidates_with_single_helpcode_impl(candidates, help_code, keymap);
        debug_assert!(matched_count <= reordered.len());
        reordered.insert(matched_count, first);
        return reordered;
    }

    reorder_candidates_with_single_helpcode_impl(candidates, help_code, keymap)
}

/// 全拼的一码辅助码只按命中关系重排，保留原首选在同组命中项中的位置。
/// 双拼的首选退避规则由 `reorder_candidates_with_single_helpcode` 提供。
pub fn reorder_candidates_with_single_helpcode_preserving_first(
    candidates: Vec<WordItem>,
    help_code: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    reorder_candidates_with_single_helpcode_impl(candidates, help_code, keymap)
}

fn reorder_candidates_with_single_helpcode_impl(
    mut candidates: Vec<WordItem>,
    help_code: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    let mut boundary = 0;
    let mut index = 0;
    while index < candidates.len() {
        let is_first = matches!(
            match_single_helpcode(&candidates[index].word, help_code, keymap),
            SingleHelpcodeMatch::First | SingleHelpcodeMatch::Both
        );
        if is_first {
            candidates[boundary..=index].rotate_right(1);
            boundary += 1;
        }
        index += 1;
    }

    index = boundary;
    while index < candidates.len() {
        let is_last = matches!(
            match_single_helpcode(&candidates[index].word, help_code, keymap),
            SingleHelpcodeMatch::Last
        );
        if is_last {
            candidates[boundary..=index].rotate_right(1);
            boundary += 1;
        }
        index += 1;
    }

    candidates
}

/// 一码严格筛选：只保留至少一个汉字命中该码的候选；未命中的候选被排除。
pub fn filter_candidates_with_single_helpcode(
    candidates: Vec<WordItem>,
    help_code: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    if help_code.len() != 1 {
        return Vec::new();
    }
    candidates
        .into_iter()
        .filter(|candidate| {
            !matches!(
                match_single_helpcode(&candidate.word, help_code, keymap),
                SingleHelpcodeMatch::None
            )
        })
        .collect()
}

/// Only the double-helpcode matches; empty unless `help_codes` is two letters.
pub fn filter_candidates_with_double_helpcodes(
    mut candidates: Vec<WordItem>,
    help_codes: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    if help_codes.len() != 2 {
        return Vec::new();
    }
    let demote_first = candidates
        .first()
        .is_some_and(|candidate| matches_double_helpcodes(&candidate.word, help_codes, keymap));
    candidates.retain(|candidate| matches_double_helpcodes(&candidate.word, help_codes, keymap));
    if demote_first && candidates.len() > 1 {
        candidates.rotate_left(1);
    }
    candidates
}

/// 一码不严格筛选时的重排：`demote_first`（偏好 `<族>_helpcode.demote_first`，默认关）开着时原首选退避，关着时保留原有相对顺序。
pub fn reorder_single_helpcode_candidates(
    candidates: Vec<WordItem>,
    help_code: &str,
    keymap: &HelpcodeKeymap,
    demote_first: bool,
) -> Vec<WordItem> {
    if demote_first {
        reorder_candidates_with_single_helpcode(candidates, help_code, keymap)
    } else {
        reorder_candidates_with_single_helpcode_preserving_first(candidates, help_code, keymap)
    }
}

/// 两码筛选：`demote_first` 开着时原首选退到命中组末尾，关着时保持词库原有顺序。
pub fn filter_double_helpcode_candidates(
    candidates: Vec<WordItem>,
    help_codes: &str,
    keymap: &HelpcodeKeymap,
    demote_first: bool,
) -> Vec<WordItem> {
    if demote_first {
        filter_candidates_with_double_helpcodes(candidates, help_codes, keymap)
    } else {
        filter_candidates_with_double_helpcodes_preserving_order(candidates, help_codes, keymap)
    }
}

/// 全拼的两码辅助码只筛选候选，保持词库原有顺序。
pub fn filter_candidates_with_double_helpcodes_preserving_order(
    mut candidates: Vec<WordItem>,
    help_codes: &str,
    keymap: &HelpcodeKeymap,
) -> Vec<WordItem> {
    if help_codes.len() != 2 {
        return Vec::new();
    }
    candidates.retain(|candidate| matches_double_helpcodes(&candidate.word, help_codes, keymap));
    candidates
}


