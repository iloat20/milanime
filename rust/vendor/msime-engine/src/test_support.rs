//! Test-only surface for root integration tests. Compiled only with the `test-support` feature.

use std::path::Path;

pub use crate::dictionary::DictRow;
use crate::dictionary::pinyin::PinyinDatabase;
use crate::pinyin::jianpin::QuerySource;

pub use crate::dictionary::fixtures::{pinyin_db, pinyin_index, PinyinRow};
pub use crate::dictionary::prefix_index::PrefixIndex;
pub use crate::dictionary::qj_index::{canonical_syllable, QjIndex, QjPattern};
pub use crate::dictionary::PinyinIndex;
pub use crate::quanpin::series::lead_literal_mixed_abbreviation_words;

/// Wrapper over the internal pinyin database so integration tests can exercise both backends.
pub struct TestPinyinDatabase(PinyinDatabase);

impl TestPinyinDatabase {
    pub fn open(path: &Path) -> Self {
        Self(PinyinDatabase::open(path))
    }

    pub fn query_single_cut_keyed(&self, segments: &[String], limit: usize) -> Vec<DictRow> {
        self.0
            .query_single_cut_keyed(segments, limit, QuerySource::Quanpin)
    }

    pub fn query_jianpin_code_sorted(&self, code: &str, limit: usize) -> Vec<DictRow> {
        self.0.query_jianpin_code_sorted(code, limit)
    }

    pub fn query_longer_phrases(
        &self,
        segments: &[String],
        extra_syllables: usize,
        limit: usize,
    ) -> Vec<DictRow> {
        self.0.query_longer_phrases(segments, extra_syllables, limit)
    }

    pub fn query_exact_segmentations_keyed_flat(
        &self,
        segmentations: &[Vec<String>],
        limit: usize,
    ) -> Vec<DictRow> {
        self.0
            .query_exact_segmentations_keyed_flat(segmentations, limit)
    }
}

/// 启动联想组装的只读测试入口：验证个人单字低置信词对被隐藏。
pub fn prediction_words_for_test(
    word: &str,
    pinyin: &str,
    personal_rows: Vec<(String, u64)>,
    dict_rows: Vec<DictRow>,
) -> Vec<String> {
    crate::session::prediction_words_for_test(word, pinyin, personal_rows, dict_rows)
}
