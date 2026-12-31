//! The providers, one per scheme family (`R/providers/provider_registry.cpp`, `pinyin_candidate_provider.cpp`): pinyin (quanpin and shuangpin engines), wubi and Japanese. Korean syllables are the text, so a Korean query answers nothing until the user opens the Hanja list, and then the embedded Hanja table (`korean::hanja`) answers it. Cantonese is answered by `msime-cantonese.db`, which is opened the first time the scheme is activated and then kept for the session, together with the Cantonese rows of the user journal (the words the user added or typing created, and learned weights; `cantonese::UserWords`). Zhuyin's editor reads `msime-zhuyin.db` itself while it converts, so the registry opens that file the first time the scheme is activated, lends the connection to each Zhuyin scheme built and takes it back when that scheme is replaced; its list rows reach the session through the scheme, never through `query`. Stroke is answered by `msime-stroke.db` the way Cantonese is: opened the first time the scheme is activated, kept for the session, and read by `query`.
//!
//! The registry answers queries and lookups only. The reference also routed `create_word` / `update_weight_by_pinyin_and_word` / `delete_by_pinyin_and_word` through it; here the session writes pins, removals and frequency learning into user_dictionary itself, choosing the dictionary kind from the selected row's scheme (overlays.md §3.3), and phrases through its own canonical-pinyin `QuanpinEngine`, so a second writer path would only diverge from it.

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;

use super::cantonese_output::CantoneseOutputOrigins;
use crate::assets;
use crate::cantonese::scheme::{deduplicate_candidates, CantoneseQueryBuffer};
use crate::cantonese::{
    CantoneseCandidate, CantoneseDictionary, CantoneseLexicon, CantoneseScheme, Inventory,
    UserWords,
};
use crate::diagnostics;
use crate::error::{EngineError, Result};
use crate::helpcode::SharedKeymap;
use crate::japanese::matrix::BestPath;
use crate::japanese::provider::WholeReadingLemma;
use crate::japanese::JapaneseProvider;
use crate::korean::hanja;
use crate::language_dictionary::{self, LanguageDictionary};
use crate::paths::RuntimePaths;
use crate::quanpin::QuanpinEngine;
use crate::shuangpin::{ShuangpinEngine, ShuangpinProfile};
use crate::stroke::scheme::StrokeQueryBuffer;
use crate::stroke::{StrokeCandidate, StrokeScheme};
use crate::types::{
    CandidateSource, QueryRequest, SchemeSet, SchemeType, SharedString, TextConversion, WordItem,
    WubiProfileKind,
};
use crate::wubi::provider::WubiProvider;

pub struct ProviderRegistry {
    /// 会话允许运行的方案；不在其中的方案没有 provider，`activate` 拒绝它们。
    enabled: SchemeSet,
    /// 全拼或五笔在 `enabled` 里时才有：五笔混拼的拼音行由它查出。
    quanpin: Option<QuanpinEngine>,
    /// 双拼在 `enabled` 里时才有。它会再打开一次 `msime-pinyin.db` 并预热 n-gram 表，这正是收窄方案要省下的。
    shuangpin: Option<ShuangpinEngine>,
    wubi: Option<WubiProvider>,
    japanese: Option<JapaneseProvider>,
    keymap: Option<SharedKeymap>,
    /// Where `msime-cantonese.db` is; empty when the host has none.
    cantonese_path: PathBuf,
    cantonese: Option<CantoneseDictionary>,
    /// 用户在个人词库里加的粤语词，每次粤语查询前按日志是否变过刷新。
    cantonese_user: UserWords,
    cantonese_scheme: Option<CantoneseScheme>,
    cantonese_candidates: Vec<CantoneseCandidate>,
    cantonese_buffer: CantoneseQueryBuffer,
    /// 粤拼候选文字的输出转换；`None` 输出词库原文。
    cantonese_output: Option<TextConversion>,
    cantonese_originals: CantoneseOutputOrigins,
    /// Where `msime-zhuyin.db` is; empty when the host has none.
    zhuyin_path: PathBuf,
    /// `msime-zhuyin.db` opened by `activate`; `None` before that and while the live Zhuyin scheme holds it.
    zhuyin: Option<LanguageDictionary>,
    /// Where `msime-stroke.db` is; empty when the host has none.
    stroke_path: PathBuf,
    /// `msime-stroke.db` opened by `activate`; `None` before that.
    stroke: Option<LanguageDictionary>,
    stroke_scheme: StrokeScheme,
    stroke_buffer: StrokeQueryBuffer,
    stroke_candidates: Vec<StrokeCandidate>,
}

/// 五笔码表所在的数据库。准备代次时单独发布的 `msime-wubi.db` 已并回工作主词库，学习、删词与个人词典也写那里，所以优先读代次的 `msime-pinyin.db`，读写落在同一个文件上。代次目录就是资源目录（只读布局）时读其中的 `msime-wubi.db`；没有代次工作副本时退回资源目录，先找拆分后的 `msime-wubi.db`，再找旧的合并发布。
pub(crate) fn wubi_database(paths: &RuntimePaths) -> PathBuf {
    [
        paths.dictionary(assets::WUBI_DICTIONARY),
        paths.dictionary(assets::MAIN_DICTIONARY),
        paths.resource(assets::WUBI_DICTIONARY),
    ]
    .into_iter()
    .find(|path| path.is_file())
    .unwrap_or_else(|| paths.resource(assets::MAIN_DICTIONARY))
}

impl ProviderRegistry {
    /// 五笔读 `wubi_database` 选出的文件，通常是代次里的 `msime-pinyin.db`； the Japanese model is the immutable resource (provider_registry.cpp:4-10). `japanese_path` 非空时改读这个位置（例如按需下载的那份），为空时读资源目录里的 `msime-japanese.dat`。`enabled` 为 [`SchemeSet::ALL`] 时四个 provider 都构造，与收窄之前相同；否则只构造 `enabled` 用得到的那些，查询不在其中的方案一律答空。
    pub fn new(
        enabled: SchemeSet,
        profile: &'static ShuangpinProfile,
        paths: &RuntimePaths,
        cantonese_path: PathBuf,
        zhuyin_path: PathBuf,
        stroke_path: PathBuf,
        japanese_path: PathBuf,
    ) -> Self {
        let japanese_model = if japanese_path.as_os_str().is_empty() {
            paths.resource(assets::JAPANESE_MODEL)
        } else {
            japanese_path
        };
        let quanpin_needed =
            enabled.contains(SchemeType::Quanpin) || enabled.contains(SchemeType::Wubi);
        Self {
            enabled,
            quanpin: quanpin_needed.then(|| QuanpinEngine::new(paths)),
            shuangpin: enabled
                .contains(SchemeType::Shuangpin)
                .then(|| ShuangpinEngine::new(profile, paths)),
            wubi: enabled.contains(SchemeType::Wubi).then(|| {
                WubiProvider::with_pinyin_dictionary(
                    &wubi_database(paths),
                    &paths.dictionary(assets::MAIN_DICTIONARY),
                )
            }),
            japanese: enabled
                .contains(SchemeType::JapaneseRomaji)
                .then(|| JapaneseProvider::new(&japanese_model)),
            keymap: None,
            cantonese_path,
            cantonese: None,
            cantonese_user: UserWords::new(paths.user(assets::USER_JOURNAL)),
            cantonese_scheme: None,
            cantonese_candidates: Vec::new(),
            cantonese_buffer: CantoneseQueryBuffer::default(),
            cantonese_output: None,
            cantonese_originals: CantoneseOutputOrigins::default(),
            zhuyin_path,
            zhuyin: None,
            stroke_path,
            stroke: None,
            stroke_scheme: StrokeScheme::new(),
            stroke_buffer: StrokeQueryBuffer::default(),
            stroke_candidates: Vec::new(),
        }
    }

    /// Opens what `scheme` reads before it becomes active, once per session: `msime-cantonese.db` for Cantonese, `msime-zhuyin.db` for Zhuyin and `msime-stroke.db` for Stroke, failing as `language_dictionary::open_read_only` does when the file is missing or of an unknown version. 日文不打开任何东西，只在后台预热 `msime-japanese.dat`，读不到也不报错（与第一个查询读不到时一样只出假名行）。Nothing for the other schemes. The caller does not activate Zhuyin while a Zhuyin scheme holds the connection, which would open the file again. 不在 `enabled` 里的方案报 `INPUT_SCHEME_NOT_ENABLED`，什么也不打开。
    pub fn activate(&mut self, scheme: SchemeType) -> Result<()> {
        if !self.enabled.contains(scheme) {
            return Err(EngineError::invalid(diagnostics::INPUT_SCHEME_NOT_ENABLED));
        }
        if scheme == SchemeType::Cantonese && self.cantonese.is_none() {
            let dictionary = CantoneseDictionary::open(&self.cantonese_path)?;
            self.cantonese_scheme = Some(CantoneseScheme::new(dictionary.inventory()));
            self.cantonese = Some(dictionary);
        }
        if scheme == SchemeType::Zhuyin && self.zhuyin.is_none() {
            self.zhuyin = Some(language_dictionary::open_read_only(&self.zhuyin_path)?);
        }
        if scheme == SchemeType::Stroke && self.stroke.is_none() {
            self.stroke = Some(language_dictionary::open_read_only(&self.stroke_path)?);
        }
        // 日文模型在后台读，不在这里等：激活发生在建会话和切方案的调用里，Android 上就是主线程。只在真切到日文时预热，构造 provider 时不读，完整版的每个用户都有这个 provider。
        if scheme == SchemeType::JapaneseRomaji {
            if let Some(japanese) = &self.japanese {
                japanese.warm_up_in_background();
            }
        }
        Ok(())
    }

    /// Lends the `msime-zhuyin.db` connection `activate` opened to the Zhuyin scheme about to be built; `None` for any other scheme, and for Zhuyin before it has been activated.
    pub fn take_dictionary(&mut self, scheme: SchemeType) -> Option<LanguageDictionary> {
        if scheme == SchemeType::Zhuyin {
            self.zhuyin.take()
        } else {
            None
        }
    }

    /// Takes back the `msime-zhuyin.db` connection of a Zhuyin scheme being replaced, so switching back to Zhuyin reuses it instead of opening the file again.
    pub fn return_dictionary(&mut self, dictionary: LanguageDictionary) {
        self.zhuyin = Some(dictionary);
    }

    pub fn set_cantonese_output_conversion(&mut self, conversion: Option<TextConversion>) {
        self.cantonese_output = conversion;
        self.cantonese_originals.clear();
    }

    pub(super) fn cantonese_dictionary_word(&self, key: &str, text: &SharedString) -> SharedString {
        self.cantonese_originals.word(key, text)
    }

    pub(super) fn cantonese_next_words(
        &self,
        display_word: &str,
        key: &str,
        dictionary_word: &str,
        limit: usize,
    ) -> Vec<(String, crate::dictionary::DictRow)> {
        self.cantonese
            .as_ref()
            .and_then(|dictionary| {
                dictionary
                    .dictionary()
                    .next_words(key, dictionary_word, limit)
                    .ok()
            })
            .unwrap_or_default()
            .into_iter()
            .filter_map(|row| {
                let converted = self
                    .cantonese_output
                    .map(|conversion| conversion.apply(&row.value));
                let text = converted.as_deref().unwrap_or(&row.value);
                let suffix = text.strip_prefix(display_word)?.to_owned();
                Some((suffix, row))
            })
            .collect()
    }

    /// The syllable inventory of the open `msime-cantonese.db`; `None` until Cantonese has been activated.
    pub fn cantonese_inventory(&self) -> Option<Arc<Inventory>> {
        self.cantonese.as_ref().map(CantoneseDictionary::inventory)
    }

    /// 粤语词库（发布的 `msime-cantonese.db` 加上日志里的粤语行）在 `key` 下有没有 `text` 这一行。粤语学习造词前用它确认词库里还没有这个词。还没激活粤语或读失败时答 true：说不准的时候当作已经有了，什么也不写。
    pub fn cantonese_has_entry(&mut self, key: &str, text: &str) -> bool {
        let Some(dictionary) = &self.cantonese else {
            return true;
        };
        self.cantonese_user.refresh();
        CantoneseLexicon::new(dictionary.dictionary(), Some(&self.cantonese_user))
            .contains(key, text)
            .unwrap_or(true)
    }

    /// 最近一次粤语查询出的行里，`key` 下的 `text` 是不是组出来的整句（`CantoneseCandidate::composed`）。只扫已有的行，不查库、不分配，选首选上屏时也能问。
    pub fn cantonese_row_is_composed(&self, key: &str, text: &str) -> bool {
        self.cantonese_candidates
            .iter()
            .any(|row| row.composed && row.key == key && row.text == text)
    }

    /// 会话允许运行的方案。
    pub fn enabled(&self) -> SchemeSet {
        self.enabled
    }

    /// 切换五笔码表版本；provider 下一次查询起读对应的表。没有五笔 provider 时什么也不做。
    pub fn set_wubi_profile(&mut self, profile: WubiProfileKind) {
        if let Some(wubi) = &mut self.wubi {
            wubi.set_profile(profile);
        }
    }

    /// Cached pinyin answers carry the old table's annotations and the online rows stored beside them, so both pinyin engines drop their caches, as the reference's setters did (quanpin/engine.h:37-41, shuangpin/shuangpin_dictionary.h:250-254). The reference left the shuangpin fuzzy cache alone; clearing it too only costs one requery.
    pub fn set_helpcode_keymap(&mut self, keymap: Option<SharedKeymap>) {
        self.keymap = keymap;
        self.reset_pinyin_caches();
    }

    fn reset_pinyin_caches(&mut self) {
        if let Some(quanpin) = &mut self.quanpin {
            quanpin.reset_cache();
        }
        if let Some(shuangpin) = &mut self.shuangpin {
            shuangpin.reset_cache();
        }
    }

    /// Pinyin rows are stamped with the request's scheme (pinyin_candidate_provider.cpp:12-28); wubi rows carry `Wubi` from their provider, and Japanese rows keep the default scheme, as the reference recorded them. 方案没有 provider（不在 `enabled` 里）时答空。
    pub fn query(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        if !request.valid {
            return Vec::new();
        }
        let keymap = self.keymap.as_deref();
        let mut candidates = match request.scheme {
            SchemeType::Quanpin => match &mut self.quanpin {
                Some(quanpin) => quanpin.query(request, keymap),
                None => return Vec::new(),
            },
            SchemeType::Shuangpin => match &mut self.shuangpin {
                Some(shuangpin) => shuangpin.query(request, keymap),
                None => return Vec::new(),
            },
            SchemeType::Wubi => {
                return self
                    .wubi
                    .as_mut()
                    .map_or_else(Vec::new, |wubi| wubi.query(request));
            }
            SchemeType::JapaneseRomaji => return self.japanese_candidates(request),
            SchemeType::Korean if request.korean_hanja => {
                return self.korean_hanja_candidates(request)
            }
            SchemeType::Cantonese => return self.cantonese_candidates(request),
            SchemeType::Stroke => return self.stroke_candidates(request),
            // 越南文和藏文在组字里直接拼出文字，没有候选；注音的列表来自它的编辑器。
            SchemeType::Korean
            | SchemeType::Zhuyin
            | SchemeType::Vietnamese
            | SchemeType::Tibetan => return Vec::new(),
        };
        for item in &mut candidates {
            item.scheme = request.scheme;
        }
        candidates
    }

    /// v0.9.101：全拼候选写入复用缓冲（逐键复用上一键 Vec 容量；方案/标记与 [Self::query] 一致）。
    pub fn query_quanpin_into(&mut self, request: &QueryRequest, out: &mut Vec<WordItem>) -> bool {
        out.clear();
        if !request.valid || request.scheme != SchemeType::Quanpin {
            return false;
        }
        let keymap = self.keymap.as_deref();
        let Some(quanpin) = &mut self.quanpin else {
            return false;
        };
        quanpin.query_into(request, keymap, out);
        for item in out.iter_mut() {
            item.scheme = request.scheme;
        }
        true
    }

    /// 五笔、日文、韩文、粤拼、注音、越南文、藏文和笔画从不回答查找（wubi_candidate_provider.h:19-22；日文那个读的是已删除的 `japanese_lexicon`）。
    pub fn find_candidate(&self, scheme: SchemeType, key: &str, value: &str) -> Option<WordItem> {
        match scheme {
            SchemeType::Quanpin => self.quanpin.as_ref()?.find_candidate(key, value),
            SchemeType::Shuangpin => self.shuangpin.as_ref()?.find_candidate(key, value),
            SchemeType::Wubi
            | SchemeType::JapaneseRomaji
            | SchemeType::Korean
            | SchemeType::Cantonese
            | SchemeType::Zhuyin
            | SchemeType::Vietnamese
            | SchemeType::Tibetan
            | SchemeType::Stroke => None,
        }
    }

    /// `scheme` 用的词库的粗俗词表（复制只是复制一个 `Arc`）：双拼取双拼词典的，其余取全拼词典的；会话还没有对应的 provider 时是内嵌表。
    pub(crate) fn offensive_words(
        &self,
        scheme: crate::types::SchemeType,
    ) -> crate::lattice::offensive::OffensiveWords {
        let table = if scheme == crate::types::SchemeType::Shuangpin {
            self.shuangpin
                .as_ref()
                .map(ShuangpinEngine::offensive_words)
        } else {
            self.quanpin.as_ref().map(QuanpinEngine::offensive_words)
        };
        table.cloned().unwrap_or_default()
    }

    /// 全拼词典里每个键最好那一行的权重，供滑行输入使用；会话没有全拼 provider 时为空。
    pub fn quanpin_best_weights(&self, keys: &[String]) -> HashMap<String, i64> {
        self.quanpin
            .as_ref()
            .map_or_else(HashMap::new, |quanpin| quanpin.best_weights(keys))
    }

    pub(super) fn wubi_next_words(&mut self, word: &str, limit: usize) -> Vec<(String, i64)> {
        self.wubi
            .as_mut()
            .map_or_else(Vec::new, |wubi| wubi.next_words(word, limit))
    }

    /// 为候选展示查询完整五笔编码；反查结果与候选一一对应，查不到时保留空字符串。没有构造五笔 provider 的会话（方案集合里没有五笔）一律是空字符串。
    pub fn reverse_wubi_codes(&mut self, candidates: &[WordItem], destination: &mut Vec<String>) {
        if destination.len() > candidates.len() {
            destination.truncate(candidates.len());
        }
        destination.resize_with(candidates.len(), String::new);
        for (code, candidate) in destination.iter_mut().zip(candidates) {
            if self
                .wubi
                .as_mut()
                .is_none_or(|wubi| !wubi.reverse_code_into(&candidate.word, code))
            {
                code.clear();
            }
        }
    }

    /// Either pinyin scheme resets both pinyin engines (pinyin_candidate_provider.cpp:44-48).
    pub fn reset_cache(&mut self, scheme: SchemeType) {
        match scheme {
            SchemeType::Quanpin | SchemeType::Shuangpin => self.reset_pinyin_caches(),
            SchemeType::Wubi => {
                if let Some(wubi) = &mut self.wubi {
                    wubi.reset_cache();
                }
            }
            SchemeType::JapaneseRomaji => {
                if let Some(japanese) = &mut self.japanese {
                    japanese.reset_cache();
                }
            }
            // `msime-cantonese.db` and `msime-stroke.db` are read-only and their rows are never rewritten, so there is no cache to drop.
            SchemeType::Korean
            | SchemeType::Cantonese
            | SchemeType::Zhuyin
            | SchemeType::Vietnamese
            | SchemeType::Tibetan
            | SchemeType::Stroke => {}
        }
    }

    /// Online rows for a request: quanpin and shuangpin series caches, the Japanese dynamic row. Wubi and Japanese take a batch only through the single-word default of `ICandidateProvider` (candidate_provider.h:27-31); wubi then accepts and drops it (wubi_candidate_provider.cpp:102-106).
    pub fn cache_dynamic_candidates_for_request(
        &mut self,
        request: &QueryRequest,
        words: &[String],
        source: CandidateSource,
    ) -> bool {
        match request.scheme {
            SchemeType::Quanpin => self
                .quanpin
                .as_mut()
                .is_some_and(|quanpin| quanpin.insert_online_words(request, words, source)),
            SchemeType::Shuangpin => self
                .shuangpin
                .as_mut()
                .is_some_and(|shuangpin| shuangpin.insert_online_words(request, words, source)),
            SchemeType::Wubi => self.wubi.is_some() && words.len() == 1,
            SchemeType::JapaneseRomaji => match (&mut self.japanese, words) {
                (Some(japanese), [word]) => {
                    japanese.cache_dynamic_candidate(&request.raw_input, word, source)
                }
                _ => false,
            },
            // 韩文、粤拼、注音、越南文、藏文和笔画不接收在线候选。
            SchemeType::Korean
            | SchemeType::Cantonese
            | SchemeType::Zhuyin
            | SchemeType::Vietnamese
            | SchemeType::Tibetan
            | SchemeType::Stroke => false,
        }
    }

    /// Remove one online provider's rows from every provider cache.
    pub fn clear_online_candidates(&mut self, source: CandidateSource) {
        if let Some(quanpin) = &mut self.quanpin {
            quanpin.clear_online_candidates(source);
        }
        if let Some(shuangpin) = &mut self.shuangpin {
            shuangpin.clear_online_candidates(source);
        }
        if let Some(japanese) = &mut self.japanese {
            japanese.clear_online_candidates(source);
        }
    }

    /// Always the pinyin provider, which answers only quanpin and shuangpin requests (pinyin_candidate_provider.cpp:31-42).
    pub fn expand_initial_candidates(
        &mut self,
        request: &QueryRequest,
        candidates: &mut Vec<WordItem>,
    ) -> bool {
        self.expand_initial_candidates_limited(request, candidates, usize::MAX)
    }

    /// v0.9.99：Quanpin 可按宿主显示上限限制首字母展开行数；其余方案保持原入口。
    pub fn expand_initial_candidates_limited(
        &mut self,
        request: &QueryRequest,
        candidates: &mut Vec<WordItem>,
        row_limit: usize,
    ) -> bool {
        match request.scheme {
            SchemeType::Quanpin => self
                .quanpin
                .as_mut()
                .is_some_and(|quanpin| quanpin.expand_initial_candidates_limited(request, candidates, row_limit)),
            SchemeType::Shuangpin => self
                .shuangpin
                .as_mut()
                .is_some_and(|shuangpin| shuangpin.expand_initial_candidates(request, candidates)),
            SchemeType::Wubi
            | SchemeType::JapaneseRomaji
            | SchemeType::Korean
            | SchemeType::Cantonese
            | SchemeType::Zhuyin
            | SchemeType::Vietnamese
            | SchemeType::Tibetan
            | SchemeType::Stroke => false,
        }
    }

    /// The `msime-cantonese.db` rows, with the user's own Cantonese words merged in, for the request's letters, read again through the activated inventory, as `CantoneseScheme::candidates` lists them. Each row is keyed by the typed letters it covers (`pinyin`, apostrophes kept) and the dictionary key it was found under (`canonical_pinyin`), which is what selecting it takes out of the composition. A read that fails answers nothing, like the wubi table.
    fn cantonese_candidates(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        let mut destination = Vec::new();
        self.query_cantonese_into(request, &mut destination);
        destination
    }

    /// 将粤拼候选直接写入会话持有的行缓冲，避免查询结果再复制一次。
    pub(super) fn query_cantonese_into(
        &mut self,
        request: &QueryRequest,
        destination: &mut Vec<WordItem>,
    ) {
        self.cantonese_originals.clear();
        if !request.valid || request.scheme != SchemeType::Cantonese {
            destination.clear();
            return;
        }
        let Some(dictionary) = self.cantonese.as_ref() else {
            destination.clear();
            return;
        };
        let Some(scheme) = &mut self.cantonese_scheme else {
            destination.clear();
            return;
        };
        scheme.set_raw_input(&request.raw_input);
        self.cantonese_user.refresh();
        fill_cantonese_candidates(
            CantoneseLexicon::new(dictionary.dictionary(), Some(&self.cantonese_user)),
            scheme,
            &mut self.cantonese_buffer,
            &mut self.cantonese_candidates,
            self.cantonese_output,
            &mut self.cantonese_originals,
            destination,
        );
    }

    /// 将活动粤拼方案直接交给 provider，避免重复过滤和复制已经规范化的输入。
    pub(super) fn query_cantonese_scheme_into(
        &mut self,
        scheme: &CantoneseScheme,
        destination: &mut Vec<WordItem>,
    ) {
        self.cantonese_originals.clear();
        let Some(dictionary) = &self.cantonese else {
            destination.clear();
            return;
        };
        self.cantonese_user.refresh();
        fill_cantonese_candidates(
            CantoneseLexicon::new(dictionary.dictionary(), Some(&self.cantonese_user)),
            scheme,
            &mut self.cantonese_buffer,
            &mut self.cantonese_candidates,
            self.cantonese_output,
            &mut self.cantonese_originals,
            destination,
        );
    }

    /// 将日文候选直接写入会话持有的行缓冲，避免查询结果再复制一次。
    pub(super) fn query_japanese_into(
        &mut self,
        request: &QueryRequest,
        destination: &mut Vec<WordItem>,
    ) {
        if let Some(japanese) = &mut self.japanese {
            japanese.query_into(request, destination);
        } else {
            destination.clear();
        }
    }

    /// 日文混输：整段罗马字读音有没有完全相同读音的词条，读音有几拍。会话不带日文（`enabled` 里没有 `JapaneseRomaji`）时没有 provider，答 `None`；其余见 `JapaneseProvider::whole_reading_lemma`。
    pub(super) fn japanese_whole_reading_lemma(
        &mut self,
        request: &QueryRequest,
    ) -> Option<WholeReadingLemma> {
        let japanese = self.japanese.as_mut()?;
        if !japanese.prepare_if_cached() {
            return None;
        }
        japanese.whole_reading_lemma(request)
    }

    /// 日文混输：整段罗马字读音的最佳整句。没有 provider 时答 `None`；其余见 `JapaneseProvider::whole_reading_best_path`。
    pub(super) fn japanese_whole_reading_best_path(
        &mut self,
        request: &QueryRequest,
    ) -> Option<BestPath> {
        self.japanese.as_mut()?.whole_reading_best_path(request)
    }

    /// 日文混输开着时由会话构造调用：在后台把日文模型读进进程级缓存，拼音组字的第一个键不必在按键线程上等这个 66 MB 的文件。没有 provider 时什么也不做。
    pub(super) fn warm_up_japanese(&self) {
        if let Some(japanese) = &self.japanese {
            japanese.warm_up_in_background();
        }
    }

    pub(super) fn query_korean_hanja_into(
        &mut self,
        request: &QueryRequest,
        destination: &mut Vec<WordItem>,
    ) {
        hanja::query_into(request, destination);
    }

    fn korean_hanja_candidates(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        hanja::candidates(request)
    }

    fn japanese_candidates(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        let mut destination = Vec::new();
        self.query_japanese_into(request, &mut destination);
        destination
    }

    /// `msime-stroke.db` 对请求笔画的单字候选，顺序同 `StrokeScheme::candidates`。每行以键入的笔画为 `pinyin`、以该字的完整笔画码为 `canonical_pinyin`；笔画不学习，这两个键只用于显示，从不写回任何词典。读失败时不给候选，与粤拼一样。
    fn stroke_candidates(&mut self, request: &QueryRequest) -> Vec<WordItem> {
        let mut destination = Vec::new();
        self.query_stroke_into(request, &mut destination);
        destination
    }

    pub(super) fn query_stroke_into(
        &mut self,
        request: &QueryRequest,
        destination: &mut Vec<WordItem>,
    ) {
        let Some(dictionary) = &self.stroke else {
            destination.clear();
            return;
        };
        self.stroke_scheme.set_raw_input(&request.raw_input);
        if self
            .stroke_scheme
            .candidates_into(
                dictionary,
                &mut self.stroke_buffer,
                &mut self.stroke_candidates,
            )
            .is_err()
        {
            destination.clear();
            return;
        }
        let candidates = &self.stroke_candidates;
        let input = self.stroke_scheme.input();
        let common = candidates.len().min(destination.len());
        for (target, candidate) in destination.iter_mut().take(common).zip(candidates.iter()) {
            target.pinyin.clear();
            target.pinyin.push_str(input);
            target.canonical_pinyin.clear();
            target.canonical_pinyin.push_str(&candidate.key);
            target.word.clear();
            target.word.push_str(&candidate.text);
            target.weight = candidate.weight;
            target.source = CandidateSource::Database;
            target.scheme = SchemeType::Stroke;
            target.fixed_position = 0;
            target.fuzzy = false;
            target.corrected_from.clear();
            target.sentence_association = false;
            target.sentence_words.clear();
            target.touch_supported = false;
            target.confident_correction = false;
        }
        if destination.len() > candidates.len() {
            destination.truncate(candidates.len());
        } else {
            destination.reserve_exact(candidates.len() - destination.len());
            destination.extend(candidates[common..].iter().map(|candidate| {
                let mut item = WordItem::new(
                    input,
                    &candidate.text,
                    candidate.weight,
                    CandidateSource::Database,
                    &candidate.key,
                );
                item.scheme = SchemeType::Stroke;
                item
            }));
        }
    }
}

fn fill_cantonese_candidates(
    lexicon: CantoneseLexicon<'_>,
    scheme: &CantoneseScheme,
    buffer: &mut CantoneseQueryBuffer,
    source: &mut Vec<CantoneseCandidate>,
    conversion: Option<TextConversion>,
    originals: &mut CantoneseOutputOrigins,
    destination: &mut Vec<WordItem>,
) {
    if scheme.candidates_into(lexicon, buffer, source).is_err() {
        destination.clear();
        return;
    }
    if let Some(conversion) = conversion {
        originals.convert(source, conversion);
        // 發、髮都转成「发」后，同一读音段里只留排在前面的那条。
        deduplicate_candidates(source, scheme.grid_composing());
    }
    let input = scheme.input();
    let common = source.len().min(destination.len());
    for (target, candidate) in destination.iter_mut().take(common).zip(source.iter()) {
        target.pinyin.clear();
        target.pinyin.push_str(&input[..candidate.end]);
        target.canonical_pinyin.clear();
        target.canonical_pinyin.push_str(&candidate.key);
        target.word.clear();
        target.word.push_str(&candidate.text);
        target.weight = candidate.weight;
        target.source = CandidateSource::Database;
        target.scheme = SchemeType::Cantonese;
        target.fixed_position = 0;
        target.fuzzy = false;
        target.corrected_from.clear();
        target.sentence_association = false;
        target.sentence_words.clear();
        target.touch_supported = false;
        target.confident_correction = false;
    }
    if destination.len() > source.len() {
        destination.truncate(source.len());
    } else {
        destination.reserve_exact(source.len() - destination.len());
        destination.extend(source[common..].iter().map(|candidate| {
            let mut item = WordItem::new(
                &input[..candidate.end],
                &candidate.text,
                candidate.weight,
                CandidateSource::Database,
                &candidate.key,
            );
            item.scheme = SchemeType::Cantonese;
            item
        }));
    }
}


