//! `QuanpinEngine` (`R/quanpin/engine.cpp`): helpcode filtering and reordering on top of the dictionary (quanpin.md §8), and the initial-candidate expansion gate (§11.5).

use std::collections::HashMap;

use crate::dictionary::DictRow;
use crate::error::Result;
use crate::helpcode::{
    filter_candidates_with_single_helpcode, filter_double_helpcode_candidates,
    reorder_single_helpcode_candidates, HelpcodeKeymap,
};
use crate::lattice::decode::PinnedSpan;
use crate::local::chaizi::component_filter;
use crate::paths::RuntimePaths;
use crate::pinyin::active_helpcode::{detect_active_helpcode_length, strip_active_helpcodes};
use crate::pinyin::segment::{cut_pinyin_by_mode, join_segments, split_segments, CutMode};
use crate::types::{CandidateSource, QueryRequest, SchemeType, WordItem};

use super::QuanpinDictionary;

pub struct QuanpinEngine {
    dictionary: QuanpinDictionary,
}

#[cfg(test)]
#[path = "engine/initial_helpcode_tests.rs"]
mod initial_helpcode_tests;

impl QuanpinEngine {
    pub fn new(paths: &RuntimePaths) -> Self {
        Self {
            dictionary: QuanpinDictionary::new(paths),
        }
    }

    /// 全拼词库的粗俗词表，见 `QuanpinDictionary::offensive_words`。
    pub(crate) fn offensive_words(&self) -> &crate::lattice::offensive::OffensiveWords {
        self.dictionary.offensive_words()
    }

    /// Double helpcode: query the base and keep matches; single: query the base and reorder; otherwise query the raw input with its segmentation, mask and fuzzy options (QE:39-81). Empty for an invalid request. 带部件辅助段（`QueryRequest::component_filter_parts`）时，再只留末字的部件对得上的行。
    ///
    /// Without a keymap every helpcode matches nothing: a double helpcode leaves no rows and a single one leaves the order alone. The reference fell back to a process-wide default table here, which the port does not keep; the session always passes the keymap it loaded.
    pub fn query(
        &mut self,
        request: &QueryRequest,
        keymap: Option<&HelpcodeKeymap>,
    ) -> Vec<WordItem> {
        if !request.valid {
            return Vec::new();
        }
        // Each setter is a no-op when the value is unchanged, so this costs nothing per keystroke. The association options and the context select the series slot rather than clearing it; only a change of the sentence-alternatives answer clears the cached lists.
        self.dictionary
            .set_sentence_alternatives(request.sentence_alternatives);
        self.dictionary.set_sentence_pool(request.sentence_pool);
        self.dictionary
            .set_sentence_scorer(&request.sentence_scorer);
        self.dictionary
            .set_sentence_association(request.sentence_association.clone());
        self.dictionary.set_first_page_rows(request.first_page_rows);
        self.dictionary
            .set_rescoring_context(&request.rescoring_context);

        let rows = self.query_rows(request, keymap);
        if request.component_filter_parts.is_empty() {
            return rows;
        }
        // 部件辅助段只筛选，不改顺序（#11804）；反引号前的拼音已经由 `query_rows` 查完。
        let mut rows = rows;
        if request.raw_input.len() == 1 {
            // 单字母音节（`a`、`e`）的首屏只有 24 行，筛之前补全，要找的生僻字往往在后面。
            self.dictionary.complete_initial_candidates(
                &request.raw_input,
                &request.segmentation,
                crate::types::request_autocorrect_mask_for(request),
                &mut rows,
            );
        }
        component_filter(rows, &request.component_filter_parts)
    }

    /// `query` 在部件辅助段筛选之前的那一步：辅助码筛选或重排，没有辅助码时按原文查。
    fn query_rows(
        &mut self,
        request: &QueryRequest,
        keymap: Option<&HelpcodeKeymap>,
    ) -> Vec<WordItem> {
        let types = crate::types::request_autocorrect_mask_for(request);
        let helpcode_length = if request.enable_quanpin_helpcode {
            detect_active_helpcode_length(&request.raw_input, &request.raw_input_with_cases)
        } else {
            0
        };
        if helpcode_length == 0 {
            let _scope = crate::hot::Scope::new(crate::hot::DICT);
            return self.dictionary.query(
                &request.raw_input,
                &request.segmentation,
                types,
                request.fuzzy_pinyin,
            );
        }

        let base = strip_active_helpcodes(&request.raw_input, &request.raw_input_with_cases);
        // 基础拼音与其候选查询使用同一个纠错掩码。
        let base_segmentation = cut_pinyin_by_mode(&base, CutMode::for_autocorrect_types(types))
            .first()
            .map(|segments| join_segments(segments))
            .unwrap_or_default();
        let codes = &request.raw_input[request.raw_input.len() - helpcode_length..];
        let mut rows =
            self.dictionary
                .query(&base, &base_segmentation, types, request.fuzzy_pinyin);
        // 有效辅助码已保证基础读音完整；单字母不能沿用首屏的 24 行截断。
        if base.len() == 1 {
            self.dictionary.complete_initial_candidates(
                &base,
                &base_segmentation,
                types,
                &mut rows,
            );
        }
        let empty = HelpcodeKeymap::default();
        let keymap = keymap.unwrap_or(&empty);
        let demote_first = request.helpcode_demote_first;
        if helpcode_length == 2 {
            filter_double_helpcode_candidates(rows, codes, keymap, demote_first)
        } else if request.strict_quanpin_helpcode {
            filter_candidates_with_single_helpcode(rows, codes, keymap)
        } else {
            reorder_single_helpcode_candidates(rows, codes, keymap, demote_first)
        }
    }

    /// v0.9.101：与 [query] 语义一致，但候选写入调用方复用缓冲 `out`，
    /// 让逐键刷新复用 ImeSession 上一键的候选 Vec 容量、避免每键重复分配整份候选 Vec。
    pub fn query_into(
        &mut self,
        request: &QueryRequest,
        keymap: Option<&HelpcodeKeymap>,
        out: &mut Vec<WordItem>,
    ) {
        out.clear();
        if !request.valid {
            return;
        }
        self.dictionary
            .set_sentence_alternatives(request.sentence_alternatives);
        self.dictionary.set_sentence_pool(request.sentence_pool);
        self.dictionary
            .set_sentence_scorer(&request.sentence_scorer);
        self.dictionary
            .set_sentence_association(request.sentence_association.clone());
        self.dictionary.set_first_page_rows(request.first_page_rows);
        self.dictionary
            .set_rescoring_context(&request.rescoring_context);

        let mut rows = self.query_rows(request, keymap);
        if request.component_filter_parts.is_empty() {
            out.extend(rows);
            return;
        }
        // 部件辅助段只筛选，不改顺序（#11804）；反引号前的拼音已经由 `query_rows` 查完。
        if request.raw_input.len() == 1 {
            // 单字母音节（`a`、`e`）的首屏只有 24 行，筛之前补全，要找的生僻字往往在后面。
            self.dictionary.complete_initial_candidates(
                &request.raw_input,
                &request.segmentation,
                crate::types::request_autocorrect_mask_for(request),
                &mut rows,
            );
        }
        out.extend(component_filter(rows, &request.component_filter_parts));
    }

    /// Only for a quanpin request with no active helpcode whose first segment is one letter (QE:83-98).
    #[allow(dead_code)]
    pub fn expand_initial_candidates(
        &mut self,
        request: &QueryRequest,
        candidates: &mut Vec<WordItem>,
    ) -> bool {
        self.expand_initial_candidates_limited(request, candidates, usize::MAX)
    }

    /// v0.9.99：可选限制首字母展开行数（宿主显示上限 80 时避免把数千行全部展开/克隆）。
    pub fn expand_initial_candidates_limited(
        &mut self,
        request: &QueryRequest,
        candidates: &mut Vec<WordItem>,
        row_limit: usize,
    ) -> bool {
        if request.scheme != SchemeType::Quanpin
            || !request.component_filter_parts.is_empty()
            || (request.enable_quanpin_helpcode
                && detect_active_helpcode_length(&request.raw_input, &request.raw_input_with_cases)
                    > 0)
        {
            return false;
        }
        let segments = split_segments(&request.segmentation);
        match segments.first() {
            Some(first) if first.len() == 1 => self.dictionary.expand_initial_candidates_limited(
                &request.raw_input,
                &request.segmentation,
                crate::types::request_autocorrect_mask_for(request),
                first,
                candidates,
                row_limit,
            ),
            _ => false,
        }
    }

    /// Put online rows into the series cache slot the request's query used, so they show on the next refresh.
    pub fn insert_online_words(
        &mut self,
        request: &QueryRequest,
        words: &[String],
        source: CandidateSource,
    ) -> bool {
        self.dictionary.insert_online_words(
            &request.raw_input,
            &request.segmentation,
            crate::types::request_autocorrect_mask_for(request),
            words,
            source,
        )
    }

    pub fn clear_online_candidates(&mut self, source: CandidateSource) {
        self.dictionary.clear_online_candidates(source);
    }

    pub fn find_candidate(&self, key: &str, value: &str) -> Option<WordItem> {
        self.dictionary.find_candidate(key, value)
    }

    pub fn knows_han_char(&self, han: &str) -> bool {
        self.dictionary.knows_han_char(han)
    }

    pub fn best_weights(&self, keys: &[String]) -> HashMap<String, i64> {
        self.dictionary.best_weights(keys)
    }

    pub fn create_word_from_canonical_pinyin(&mut self, pinyin: &str, word: &str) -> Result<()> {
        self.dictionary
            .create_word_from_canonical_pinyin(pinyin, word)
    }

    pub fn conversion_rows(&mut self, span: &[String], limit: usize) -> Vec<DictRow> {
        self.dictionary.conversion_rows(span, limit)
    }

    pub fn convert_pinned(&mut self, syllables: &[String], pins: &[PinnedSpan]) -> Vec<PinnedSpan> {
        self.dictionary.convert_pinned(syllables, pins)
    }

    /// 带神经重排的钉住转换，供中英混输里的中文段复用整句的键盘句子模型。
    pub fn convert_pinned_reranked(
        &mut self,
        syllables: &[String],
        pins: &[PinnedSpan],
    ) -> Vec<PinnedSpan> {
        self.dictionary.convert_pinned_reranked(syllables, pins)
    }

    /// 打开键盘句子模型重排（`SentenceAssociationOptions::neural_keyboard`）时加载模型。
    /// 给的是引用：选项没变时不再复制一份。混输每次候选查询都会同步一次，这条路径按分配次数计预算。
    pub fn set_sentence_association_ref(
        &mut self,
        options: &crate::types::SentenceAssociationOptions,
    ) {
        self.dictionary.set_sentence_association_ref(options);
    }

    /// 神经重排依赖的上文语境。
    pub fn set_rescoring_context(&mut self, context: &str) {
        self.dictionary.set_rescoring_context(context);
    }

    /// 拼整句时给前缀打分的模型，混输中文段与 26 键全拼共用。
    pub fn set_sentence_scorer(&mut self, scorer: &crate::ordering::SentenceScorerHandle) {
        self.dictionary.set_sentence_scorer(scorer);
    }

    pub fn reset_cache(&mut self) {
        self.dictionary.reset_cache()
    }
}


