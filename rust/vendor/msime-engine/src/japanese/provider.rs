//! The Japanese candidate provider (schemes-lang.md §5.5), without the dropped `japanese_lexicon` step. Display order is insertion order; nothing is re-sorted by weight.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use super::decoder::JapaneseDictionary;
#[cfg(test)]
use super::matrix::search_converted;
use super::matrix::{best_path, search_converted_into, BestPath, JapaneseConversion};
use super::romaji::{
    convert_romaji_into, count_morae, hiragana_to_katakana_into, is_single_kana_conversion,
    kana_for_romaji_prefix_view, RomajiConversion,
};
use crate::cache::FifoCache;
use crate::types::{CandidateSource, QueryRequest, SchemeType, WordItem};

pub const DYNAMIC_CACHE_CAPACITY: usize = 128;

const KANA_WEIGHT: i64 = 1_000_000;
/// 读音完整时平假名所在的最晚位置（从 0 数），首位留给最可能的转换。
const KANA_SLOT: usize = 1;
const KATAKANA_WEIGHT: i64 = 999_999;
const PREFIX_LEMMA_BASE: i64 = 980_000;
const SENTENCE_BASE: i64 = 900_000;
const PENDING_PREFIX_LEMMAS: usize = 24;
const READING_PREFIX_LEMMAS: usize = 16;
const SENTENCE_LIMIT: usize = 12;
/// 完整读音接在列表末尾的同音词条上限，只防异常模型；Mozc 词库最大的读音组（こうじ）是 286 条。
const EXACT_READING_LEMMAS: usize = 512;
/// Two kana: a one-kana reading is already answered by the kana rows and the sentence search.
const MIN_PREFIX_READING_BYTES: usize = 6;

#[cfg(test)]
fn join_reading(prefix: &str, suffix: &str) -> String {
    let mut reading = String::with_capacity(prefix.len() + suffix.len());
    reading.push_str(prefix);
    reading.push_str(suffix);
    reading
}

/// 整段读音的精确词条和长度，见 [`JapaneseProvider::whole_reading_lemma`]。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct WholeReadingLemma {
    /// 整段读音正好是某个词条的读音。
    pub exact: bool,
    /// 读音的拍数（`count_morae`：拗音、ふぁ一类的小写假名不单算）。
    pub morae: usize,
}

pub struct JapaneseProvider {
    model: PathBuf,
    /// `None` until the first query, then the shared model or `Some(None)` when it is missing or invalid; a failed load is not retried by this provider, as in the reference.
    dictionary: Option<Option<Arc<JapaneseDictionary>>>,
    dynamic: FifoCache<String, Vec<WordItem>>,
    conversion: RomajiConversion,
    katakana: String,
    sentences: Vec<JapaneseConversion>,
    /// 同音词排名缓冲，跨查询复用。
    exact_ranking: Vec<(i32, u32)>,
}

/// 按插入顺序保留唯一词面；`used` 之后是上次查询留下的可复用行。
struct Rows<'a> {
    items: Vec<WordItem>,
    code: &'a str,
    used: usize,
}

impl Rows<'_> {
    fn reserve(&mut self, additional: usize) {
        self.items.reserve(additional);
    }

    fn contains_word(&self, word: &str) -> bool {
        self.items[..self.used].iter().any(|item| item.word == word)
    }

    fn push(&mut self, word: &str, weight: i64, source: CandidateSource) {
        // 只扫描本次已写入的行，尾部旧行不参与去重。
        if word.is_empty() || self.contains_word(word) {
            return;
        }
        if let Some(item) = self.items.get_mut(self.used) {
            item.pinyin.clear();
            item.pinyin.push_str(self.code);
            item.canonical_pinyin.clear();
            item.canonical_pinyin.push_str(self.code);
            item.word.clear();
            item.word.push_str(word);
            item.weight = weight;
            item.source = source;
            item.scheme = SchemeType::Quanpin;
            item.fixed_position = 0;
            item.fuzzy = false;
            item.corrected_from.clear();
            item.sentence_association = false;
            item.sentence_words.clear();
            item.touch_supported = false;
            item.confident_correction = false;
        } else {
            self.items
                .push(WordItem::new(self.code, word, weight, source, self.code));
        }
        self.used += 1;
    }

    fn push_kana(&mut self, hiragana: &str, katakana: &str) {
        self.push(hiragana, KANA_WEIGHT, CandidateSource::Generated);
        self.push(katakana, KATAKANA_WEIGHT, CandidateSource::Generated);
    }

    /// 把已在列表里的 `word` 挪到不晚于 `slot` 的位置，其余行保持相对顺序。
    fn promote(&mut self, word: &str, slot: usize) {
        let Some(index) = self.items[..self.used]
            .iter()
            .position(|item| item.word == word)
        else {
            return;
        };
        if index > slot {
            self.items[slot..=index].rotate_right(1);
        }
    }

    fn finish_into(mut self, destination: &mut Vec<WordItem>) {
        self.items.truncate(self.used);
        *destination = self.items;
    }
}

impl JapaneseProvider {
    /// 构造时不读模型：完整版的每个会话都会构造这个 provider，不管用户加没加日文键盘。模型在方案切到日文时由 [`JapaneseProvider::warm_up_in_background`] 在后台读，最晚在第一个查询时读，所以从不打日文的会话不会碰这个 66 MB 的文件；模型缺失时只出假名行。
    pub fn new(model: &Path) -> Self {
        Self {
            model: model.to_path_buf(),
            dictionary: None,
            dynamic: FifoCache::new(DYNAMIC_CACHE_CAPACITY),
            conversion: RomajiConversion::default(),
            katakana: String::new(),
            sentences: Vec::new(),
            exact_ranking: Vec::new(),
        }
    }

    pub fn query(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        let mut destination = Vec::new();
        self.query_into(request, &mut destination);
        destination
    }

    /// 将日文查询直接写入已有候选行，保留列表和字符串容量。
    pub(crate) fn query_into(&mut self, request: &QueryRequest, destination: &mut Vec<WordItem>) {
        if !request.valid || request.scheme != SchemeType::JapaneseRomaji {
            destination.clear();
            return;
        }
        let mut rows = Rows {
            items: std::mem::take(destination),
            code: &request.raw_input_with_cases,
            used: 0,
        };
        // A bare minus opens a composition whose first choice is the long-vowel mark, with the plain hyphen kept as the alternative.
        if request.raw_input == "-" {
            rows.push("ー", KANA_WEIGHT, CandidateSource::Generated);
            rows.push("-", KATAKANA_WEIGHT, CandidateSource::Generated);
            rows.finish_into(destination);
            return;
        }
        convert_romaji_into(&request.raw_input, &mut self.conversion);
        let dictionary = self.dictionary();
        let conversion = &self.conversion;
        hiragana_to_katakana_into(&conversion.hiragana, &mut self.katakana);
        let kana_first = is_single_kana_conversion(conversion);
        if kana_first {
            rows.push_kana(&conversion.hiragana, &self.katakana);
        }

        if let Some(dictionary) = &dictionary {
            // 待定字母的前缀词条先展示；完整读音先展示转换，再追加预测，避免较长联想挤走当前词。
            let complete_prediction = conversion.pending.is_empty()
                && conversion.hiragana.len() >= MIN_PREFIX_READING_BYTES;
            if !conversion.hiragana.is_empty() && !conversion.pending.is_empty() {
                // 前缀视图已限制为待定字母能拼出的假名。一个读音有多种合法拼法，不能再用反查首选拼法过滤：しし反查为 `shishi`，会被 `sis` 错误排除。
                let pending_kana = kana_for_romaji_prefix_view(&conversion.pending);
                rows.reserve(
                    pending_kana
                        .len()
                        .saturating_mul(PENDING_PREFIX_LEMMAS)
                        .saturating_add(SENTENCE_LIMIT + 1),
                );
                if let Some(first) = pending_kana.first() {
                    let suffix_capacity = if pending_kana.len() == 1 {
                        first.len()
                    } else {
                        pending_kana
                            .iter()
                            .map(|kana| kana.len())
                            .max()
                            .unwrap_or(0)
                    };
                    let mut prefix =
                        String::with_capacity(conversion.hiragana.len() + suffix_capacity);
                    prefix.push_str(&conversion.hiragana);
                    for kana in pending_kana {
                        // 公共读音始终保留，截断边界是完整 UTF-8 文本的末尾。
                        prefix.truncate(conversion.hiragana.len());
                        prefix.push_str(kana);
                        dictionary.for_each_prefix_lemma_view(
                            &prefix,
                            PENDING_PREFIX_LEMMAS,
                            |lemma| {
                                rows.push(
                                    lemma.surface,
                                    PREFIX_LEMMA_BASE - i64::from(lemma.word_cost),
                                    CandidateSource::Database,
                                );
                            },
                        );
                    }
                }
            }
            rows.reserve(
                usize::from(complete_prediction)
                    .saturating_mul(READING_PREFIX_LEMMAS)
                    .saturating_add(SENTENCE_LIMIT + 1),
            );
            search_converted_into(dictionary, conversion, SENTENCE_LIMIT, &mut self.sentences);
            // 消费后释放句子文本，仅保留固定结果限额所需的向量容量。
            for sentence in self.sentences.drain(..) {
                rows.push(
                    &sentence.text,
                    SENTENCE_BASE - sentence.cost,
                    CandidateSource::Database,
                );
            }
            if complete_prediction {
                dictionary.for_each_prefix_lemma_view(
                    &conversion.hiragana,
                    READING_PREFIX_LEMMAS,
                    |lemma| {
                        rows.push(
                            lemma.surface,
                            PREFIX_LEMMA_BASE - i64::from(lemma.word_cost),
                            CandidateSource::Database,
                        );
                    },
                );
            }
        }

        if !conversion.hiragana.is_empty() && !kana_first {
            rows.push_kana(&conversion.hiragana, &self.katakana);
            // 读音完整时，平假名本身最晚排在第二位。词库里没有这个假名词条时，它原本跟在全部汉字和联想后面：`tyou`/`chou` 的ちょう排在第 23 个，用户以为打不出来；有词条的きょう、にほん本来就在第二位。
            if conversion.pending.is_empty() {
                rows.promote(&conversion.hiragana, KANA_SLOT);
            }
        }

        if let Some(dynamic) = self.dynamic.get_ref(&request.raw_input) {
            let mut insertion = rows.used.min(if kana_first { 2 } else { 1 });
            for item in dynamic {
                // Dynamic rows are bounded by the cache quota; keep the word index in sync while inserting them.
                if rows.contains_word(&item.word) {
                    continue;
                }
                if let Some(target) = rows.items.get_mut(rows.used) {
                    target.pinyin.clone_from(&item.pinyin);
                    target.canonical_pinyin.clone_from(&item.canonical_pinyin);
                    target.word.clone_from(&item.word);
                    target.weight = item.weight;
                    target.source = item.source;
                    target.scheme = item.scheme;
                    target.fixed_position = item.fixed_position;
                    target.fuzzy = item.fuzzy;
                    target.corrected_from.clone_from(&item.corrected_from);
                    target.sentence_association = item.sentence_association;
                    target.sentence_words.clone_from(&item.sentence_words);
                    target.touch_supported = item.touch_supported;
                    target.confident_correction = item.confident_correction;
                } else {
                    rows.items.push(item.clone());
                }
                rows.used += 1;
                rows.items[insertion..rows.used].rotate_right(1);
                insertion += 1;
            }
        }

        // 读音完整时，把这个读音的全部同音词按成本接在最后（#7353）。句子和预测各有限额，しょう在 Mozc 词库里的六十多个词面原本只有十几个能进列表，生僻词翻多少页都翻不到；接在片假名和云候选之后，前面各行与原来一样，已列出的词由去重跳过。必须排在云候选插入之后：云候选只跳过前面已有的词，若同音词先接上，与同音词同名的云答案会被当成重复丢掉，既失去第二位（单个假名时第三位），也丢了云来源。
        if let Some(dictionary) = &dictionary {
            if conversion.pending.is_empty() {
                dictionary.for_each_exact_lemma_view_reusing(
                    &conversion.hiragana,
                    EXACT_READING_LEMMAS,
                    &mut self.exact_ranking,
                    |lemma| {
                        rows.push(
                            lemma.surface,
                            PREFIX_LEMMA_BASE - i64::from(lemma.word_cost),
                            CandidateSource::Database,
                        );
                    },
                );
            }
        }
        rows.finish_into(destination);
    }

    /// Only a non-empty cloud word; replaces the previous cloud row for that code.
    pub fn cache_dynamic_candidate(
        &mut self,
        code: &str,
        word: &str,
        source: CandidateSource,
    ) -> bool {
        if code.is_empty() || word.is_empty() || source != CandidateSource::CloudSuggestion {
            return false;
        }
        let mut items = self.dynamic.get_ref_by(code).cloned().unwrap_or_default();
        items.retain(|item| item.source != source);
        items.push(WordItem::new(code, word, 1, source, code));
        self.dynamic.insert(code.to_owned(), items);
        true
    }

    /// Remove one provider's rows from cached Japanese readings.
    pub fn clear_online_candidates(&mut self, source: CandidateSource) {
        self.dynamic.retain_mut(|_, rows| {
            rows.retain(|item| item.source != source);
            !rows.is_empty()
        });
    }

    /// Clears the dynamic rows and keeps the model: it is immutable and shared process-wide.
    pub fn reset_cache(&mut self) {
        self.dynamic.clear();
    }

    /// 方案切到日文时调用：本 provider 还没拿到模型，就在后台线程把它读进进程级缓存，第一个假名不必在按键线程上等它。
    pub fn warm_up_in_background(&self) {
        if self.dictionary.is_none() {
            JapaneseDictionary::warm_up_in_background(&self.model);
        }
    }

    /// 连续多语言输入只接收已就绪的模型；未命中不记为加载失败，下次按键仍可接收后台结果。
    pub(crate) fn prepare_if_cached(&mut self) -> bool {
        if self.dictionary.as_ref().is_some_and(Option::is_some) {
            return true;
        }
        if let Some(dictionary) = JapaneseDictionary::cached(&self.model) {
            self.dictionary = Some(Some(dictionary));
            return true;
        }
        false
    }

    /// 整段罗马字读音有没有完全相同读音的词条，以及读音有几拍（日文混输「精确」信号的原料，规则见 `ImeSession::mixed_japanese_conversion`）。`request` 是日文请求，同 [`JapaneseProvider::query_into`]；读音还有待定字母、不到两个假名，或者模型缺失时答 `None`：只能给假名行的时候不算日文。
    pub(crate) fn whole_reading_lemma(
        &mut self,
        request: &QueryRequest,
    ) -> Option<WholeReadingLemma> {
        let dictionary = self.whole_reading_dictionary(request)?;
        let mut exact = false;
        dictionary.for_each_exact_lemma_view(&self.conversion.hiragana, 1, |_| exact = true);
        Some(WholeReadingLemma {
            exact,
            morae: count_morae(&self.conversion.hiragana),
        })
    }

    /// 整段罗马字读音的最佳整句和它用了几个未知假名（日文混输的转换文字和「认得」信号），与 `query_into` 第一行的整句是同一条路径。答 `None` 的条件同 [`JapaneseProvider::whole_reading_lemma`]。
    pub(crate) fn whole_reading_best_path(&mut self, request: &QueryRequest) -> Option<BestPath> {
        let dictionary = self.whole_reading_dictionary(request)?;
        best_path(&dictionary, &self.conversion.hiragana)
    }

    /// 把整段读音转换进 `self.conversion`，读音完整、至少两个假名、模型读得到时交回模型。
    fn whole_reading_dictionary(
        &mut self,
        request: &QueryRequest,
    ) -> Option<Arc<JapaneseDictionary>> {
        if !request.valid || request.scheme != SchemeType::JapaneseRomaji {
            return None;
        }
        convert_romaji_into(&request.raw_input, &mut self.conversion);
        if !self.conversion.complete || self.conversion.hiragana.chars().nth(1).is_none() {
            return None;
        }
        self.dictionary()
    }

    fn dictionary(&mut self) -> Option<Arc<JapaneseDictionary>> {
        self.dictionary
            .get_or_insert_with(|| JapaneseDictionary::shared(&self.model))
            .clone()
    }
}


