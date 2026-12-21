//! Test fixtures: tiny `msime-pinyin.db` / `msime-english.db` files with the shipped schemas (data-formats.md §4.1, §5).

use std::path::{Path, PathBuf};

use rusqlite::Connection;

/// `(table, key, value, weight)`; `jp` is derived the way the builder does, one first letter per syllable.
pub type PinyinRow<'a> = (&'a str, &'a str, &'a str, i64);

pub fn pinyin_db(directory: &Path, rows: &[PinyinRow<'_>]) -> PathBuf {
    let path = directory.join("msime-pinyin.db");
    let connection = Connection::open(&path).unwrap();
    for (table, key, value, weight) in rows {
        connection
            .execute_batch(&format!(
                "CREATE TABLE IF NOT EXISTS \"{table}\" (\"key\" text, \"jp\" text, \"value\" text, \"weight\" integer default 0);"
            ))
            .unwrap();
        let jp: String = key
            .split('\'')
            .filter_map(|syllable| syllable.chars().next())
            .collect();
        connection
            .execute(
                &format!(
                    "INSERT INTO \"{table}\" (key, jp, value, weight) VALUES (?1, ?2, ?3, ?4)"
                ),
                (key, jp, value, weight),
            )
            .unwrap();
    }
    path
}

/// 写出一份与 `prefix_index.rs` 顶部布局一致的最小 IDXM v1 索引，供双后端测试使用。
pub fn pinyin_index(directory: &Path, rows: &[PinyinRow<'_>]) -> PathBuf {
    const HEADER_SIZE: usize = 80;
    const ROW_SIZE: usize = 22;
    const ENTRY_SIZE: usize = 10;

    struct Row {
        key: String,
        jp: String,
        value: String,
        weight: i32,
    }

    let mut rows: Vec<Row> = rows
        .iter()
        .map(|(_, key, value, weight)| Row {
            key: (*key).to_owned(),
            jp: key
                .split('\'')
                .filter_map(|syllable| syllable.chars().next())
                .collect(),
            value: (*value).to_owned(),
            weight: *weight as i32,
        })
        .collect();
    // 与 tools/build_pinyin_index.py 的稳定排序规则一致：同 key 内 weight 降序、value 升序。
    rows.sort_by(|a, b| {
        a.key
            .cmp(&b.key)
            .then_with(|| b.weight.cmp(&a.weight))
            .then_with(|| a.value.cmp(&b.value))
    });

    let mut key_blob = Vec::new();
    let mut jp_blob = Vec::new();
    let mut val_blob = Vec::new();
    let mut row_records = Vec::with_capacity(rows.len() * ROW_SIZE);
    let mut exact_entries = Vec::with_capacity(rows.len() * ENTRY_SIZE);
    let mut jp_rows: Vec<(String, usize, usize, usize)> = Vec::new();

    fn push_u16(out: &mut Vec<u8>, value: usize) {
        out.extend_from_slice(&(u16::try_from(value).unwrap()).to_le_bytes());
    }
    fn pack_blob(blob: &mut Vec<u8>, text: &str) -> (usize, usize) {
        let off = blob.len();
        blob.extend_from_slice(text.as_bytes());
        (off, text.len())
    }
    fn push_entry(out: &mut Vec<u8>, off: usize, len: usize, row_index: usize) {
        out.extend_from_slice(&(u32::try_from(off).unwrap()).to_le_bytes());
        out.extend_from_slice(&(u16::try_from(len).unwrap()).to_le_bytes());
        out.extend_from_slice(&(u32::try_from(row_index).unwrap()).to_le_bytes());
    }

    for (row_index, row) in rows.iter().enumerate() {
        let (key_off, key_len) = pack_blob(&mut key_blob, &row.key);
        let (jp_off, jp_len) = pack_blob(&mut jp_blob, &row.jp);
        let (val_off, val_len) = pack_blob(&mut val_blob, &row.value);
        let start = row_records.len();
        row_records.extend_from_slice(&(u32::try_from(key_off).unwrap()).to_le_bytes());
        push_u16(&mut row_records, key_len);
        row_records.extend_from_slice(&(u32::try_from(val_off).unwrap()).to_le_bytes());
        push_u16(&mut row_records, val_len);
        row_records.extend_from_slice(&(u32::try_from(jp_off).unwrap()).to_le_bytes());
        push_u16(&mut row_records, jp_len);
        row_records.extend_from_slice(&row.weight.to_le_bytes());
        debug_assert_eq!(row_records.len() - start, ROW_SIZE);

        push_entry(&mut exact_entries, key_off, key_len, row_index);
        if !row.jp.is_empty() {
            jp_rows.push((row.jp.clone(), jp_off, jp_len, row_index));
        }
    }

    // jp_arr 按 jp 升序，同 jp 保持 rows_arr 的稳定次序。
    jp_rows.sort_by(|a, b| a.0.cmp(&b.0));
    let mut jp_entries = Vec::with_capacity(jp_rows.len() * ENTRY_SIZE);
    for (_, jp_off, jp_len, row_index) in jp_rows {
        push_entry(&mut jp_entries, jp_off, jp_len, row_index);
    }

    let mut body = Vec::new();
    let mut sections = [(0usize, 0usize); 6];
    let blobs = [&key_blob, &jp_blob, &val_blob];
    for (slot, blob) in blobs.iter().enumerate() {
        sections[slot] = (HEADER_SIZE + body.len(), blob.len());
        body.extend_from_slice(blob);
    }
    for (slot, entries) in [(3, &exact_entries), (4, &jp_entries)] {
        sections[slot] = (HEADER_SIZE + body.len(), entries.len());
        body.extend_from_slice(entries);
    }
    sections[5] = (HEADER_SIZE + body.len(), row_records.len());
    body.extend_from_slice(&row_records);

    let mut bytes = Vec::with_capacity(HEADER_SIZE + body.len());
    bytes.extend_from_slice(b"IDXM");
    for value in [
        1u32,
        rows.len() as u32,
        rows.len() as u32,
        (jp_entries.len() / ENTRY_SIZE) as u32,
        0u32,
    ] {
        bytes.extend_from_slice(&value.to_le_bytes());
    }
    for (off, size) in sections {
        bytes.extend_from_slice(&(off as u32).to_le_bytes());
        bytes.extend_from_slice(&(size as u32).to_le_bytes());
    }
    bytes.resize(HEADER_SIZE, 0);
    bytes.extend_from_slice(&body);

    let path = directory.join("msime-pinyin.idx");
    std::fs::write(&path, bytes).unwrap();
    assert!(
        crate::dictionary::prefix_index::PrefixIndex::load(&path).is_some(),
        "fixture IDXM 索引必须可加载"
    );
    path
}

/// `(word, display, weight)` plus en→zh and zh→en glosses, in the v3 shape.
pub fn english_db(
    directory: &Path,
    words: &[(&str, &str, i64)],
    en_zh: &[(&str, &str)],
    zh_en: &[(&str, &str)],
) -> PathBuf {
    let path = directory.join("msime-english.db");
    super::english::ensure_english_schema(&path).unwrap();
    let connection = Connection::open(&path).unwrap();
    for word in words {
        connection
            .execute(
                "INSERT INTO english_words(word,display,weight) VALUES(?1,?2,?3)",
                *word,
            )
            .unwrap();
    }
    for gloss in en_zh {
        connection
            .execute(
                "INSERT INTO en_zh_glosses(english,chinese_gloss) VALUES(?1,?2)",
                *gloss,
            )
            .unwrap();
    }
    for gloss in zh_en {
        connection
            .execute(
                "INSERT INTO zh_en_glosses(chinese,english_gloss) VALUES(?1,?2)",
                *gloss,
            )
            .unwrap();
    }
    path
}

/// The real resource set for the eval-backed tests, or `None` with the reason printed.
pub fn eval_resources(test: &str) -> Option<PathBuf> {
    match std::env::var_os("MSIME_EVAL_RESOURCES") {
        Some(path) if !path.is_empty() => Some(PathBuf::from(path)),
        _ => {
            println!("{test}: skipped, MSIME_EVAL_RESOURCES is not set");
            None
        }
    }
}
