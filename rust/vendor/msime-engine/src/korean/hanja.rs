//! 韩文音节可转换成的 Hanja：libhangul 在提交 717409ce61524bb3d8426060a384822f21354c62 的单音节读音（BSD-3-Clause，见 `resources/licenses/libhangul-hanja-BSD-3-Clause.txt`），msime-dictionary 把它原样收为 `sources/korean/hanja.txt`；`resources/dictionary-sources.lock.json` 用 `libhangul` 引用记下这个提交。
//!
//! `hanja.tsv` 由 `msime-dict-build hanja` 生成并内嵌，不需要下载、也不需要磁盘上的文件，留在干净的只读页里。每行 `音节<TAB>汉字<TAB>训音`：音节按码位排，每个音节先列有训音的字，再列无训音的非简体字形，最后列无训音且只作简体字形的字（只指向另一个字的注释，如 `啍과 同字`，不算训音），三组内部各按 libhangul 的次序（大体按使用频率）；训音是源文件的 훈음（나라 이름 한），约四分之三的行没有，为空。运行时只建音节索引，行在被查到时才从表里读。

use std::collections::HashMap;
use std::ops::Range;
use std::sync::OnceLock;

use crate::types::{CandidateSource, QueryRequest, SchemeType, WordItem};

const TABLE: &str = include_str!("hanja.tsv");

/// 只读浏览内嵌汉字表，编码用韩文读音；此表按来源顺序排序，没有数值权重。
pub(crate) fn browse(query: &str, offset: usize, limit: usize) -> Vec<crate::dictionary::DictRow> {
    TABLE
        .lines()
        .filter_map(|line| {
            let mut fields = line.split('\t');
            let (key, value) = (fields.next()?, fields.next()?);
            (query.is_empty() || key.starts_with(query) || value.contains(query))
                .then_some((key, value))
        })
        .skip(offset)
        .take(limit)
        .map(|(key, value)| crate::dictionary::DictRow {
            key: key.to_owned(),
            value: value.to_owned(),
            weight: 0,
        })
        .collect()
}

/// Byte range and row count of each syllable's lines in `TABLE`.
fn index() -> &'static HashMap<&'static str, (Range<usize>, usize)> {
    static INDEX: OnceLock<HashMap<&'static str, (Range<usize>, usize)>> = OnceLock::new();
    INDEX.get_or_init(|| {
        let mut index: HashMap<&'static str, (Range<usize>, usize)> = HashMap::new();
        let mut start = 0;
        for line in TABLE.split_inclusive('\n') {
            let end = start + line.len();
            if let Some((syllable, _)) = line.split_once('\t') {
                index
                    .entry(syllable)
                    .and_modify(|(range, count)| {
                        range.end = end;
                        *count += 1;
                    })
                    .or_insert((start..end, 1));
            }
            start = end;
        }
        index
    })
}

/// The Hanja of `syllable` in table order, each with its gloss (empty where the source has none). Nothing for text the table does not list as one syllable, such as a lone jamo or two syllables.
pub fn readings(syllable: &str) -> impl Iterator<Item = (&'static str, &'static str)> {
    let lines = index()
        .get(syllable)
        .map_or("", |(range, _)| &TABLE[range.clone()]);
    lines.lines().filter_map(|line| {
        let mut fields = line.split('\t');
        let (_, hanja, gloss) = (fields.next()?, fields.next()?, fields.next()?);
        Some((hanja, gloss))
    })
}

fn reading_count(syllable: &str) -> usize {
    index().get(syllable).map_or(0, |(_, count)| *count)
}

/// The 훈음 of `hanja` read as `syllable`; empty when the source has none or the pair is not in the table.
pub fn gloss(syllable: &str, hanja: &str) -> &'static str {
    readings(syllable)
        .find(|(candidate, _)| *candidate == hanja)
        .map_or("", |(_, gloss)| gloss)
}

/// The candidate rows of an open Hanja list: the composing syllable's Hanja in table order. Each row carries the key letters as its code, as Japanese rows carry their romaji, so choosing one completes the composition; it is a `Database` row rather than `Generated`, which the runtime reads as a whole-sentence reading, and it is never learned (the session commits Korean rows without learning).
pub fn candidates(request: &QueryRequest) -> Vec<WordItem> {
    let mut candidates = Vec::with_capacity(reading_count(&request.normalized_segmentation));
    query_into(request, &mut candidates);
    candidates
}

/// 将 Hanja 候选写入已有行缓冲，避免韩文列表每次刷新都重新分配候选字符串。
pub fn query_into(request: &QueryRequest, destination: &mut Vec<WordItem>) {
    let readings = readings(&request.normalized_segmentation);
    let mut used = 0;
    for (hanja, _) in readings {
        if let Some(item) = destination.get_mut(used) {
            item.pinyin.clear();
            item.pinyin.push_str(&request.raw_input_with_cases);
            item.canonical_pinyin.clear();
            item.word.clear();
            item.word.push_str(hanja);
            item.weight = 0;
            item.source = CandidateSource::Database;
            item.scheme = SchemeType::Korean;
            item.fixed_position = 0;
            item.fuzzy = false;
            item.corrected_from.clear();
            item.sentence_association = false;
            item.sentence_words.clear();
            item.touch_supported = false;
            item.confident_correction = false;
        } else {
            let mut item = WordItem::new(
                &request.raw_input_with_cases,
                hanja,
                0,
                CandidateSource::Database,
                "",
            );
            item.scheme = SchemeType::Korean;
            destination.push(item);
        }
        used += 1;
    }
    destination.truncate(used);
}


