//! 粗俗词不当首选、不进歧义输入的首屏。
//!
//! 维护者 2026-11-04 定的粗俗内容政策：粗俗词本身（傻逼、鸡巴）留在词库里，但不得当首选，也不得出现在前缀、部分候选、简拼和九键、14 键歧义码的首屏；流行的轻度粗口（牛逼、卧槽）照样当 26 键的首选，只是不进九键、14 键歧义码的首屏。词表见 `lattice::offensive`。`lattice::offensive` 原来只管拼整句、纠错和联想，词库行本身不受影响，所以 九键 2435422 的首选是只有占位权重 100 的 别鸡巴，九键 内容（63476）第 2 位是英文 Negro。
//!
//! 这里只挪位置，不删行：往后翻页照样选得到，26 键上把一个粗俗词的完整拼写打全时它仍在首屏（只是不在第一位）。挪到首屏之后的行保持原来的先后，首屏空出来的位置由后面的行依次补上。用户固定了位置的行不受影响：调用方在应用固定位置之前调用这里，固定位置照旧生效。

use crate::lattice::offensive::{
    is_mild_slang, is_mild_slang_sentence, is_offensive_english, OffensiveWords,
};
use crate::shuangpin::utils::encode_pinyin;
use crate::shuangpin::ShuangpinProfile;
use crate::types::{CandidateSource, SchemeType, WordItem};

/// 一行候选要挪到哪里。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Demotion {
    /// 不动。
    Keep,
    /// 不当首选，首屏其余位置可以。
    OffLead,
    /// 挪出首屏。
    OffPage,
}

/// 按 `demotion` 把行挪出首选或首屏，`page` 是每页候选数（0 当作 1）。首屏里没有要挪的行时不分配内存、不动列表。全是要挪的行时它们按原来的先后接在后面，所以只剩粗俗词时它照样是第一行。
pub(crate) fn keep_off_first_page(
    list: &mut Vec<WordItem>,
    page: usize,
    mut demotion: impl FnMut(&WordItem) -> Demotion,
) {
    let page = page.max(1);
    let needs_moving =
        list.iter()
            .take(page)
            .enumerate()
            .any(|(index, item)| match demotion(item) {
                Demotion::Keep => false,
                Demotion::OffLead => index == 0,
                Demotion::OffPage => true,
            });
    if !needs_moving {
        return;
    }
    let rows = std::mem::take(list);
    list.reserve(rows.len());
    let mut off_lead = Vec::new();
    let mut off_page = Vec::new();
    for item in rows {
        // 首屏排满之后的行不再判断，原样接上。
        let kind = if list.len() < page {
            demotion(&item)
        } else {
            Demotion::Keep
        };
        match kind {
            Demotion::OffPage => {
                off_page.push(item);
                continue;
            }
            Demotion::OffLead if list.is_empty() => {
                off_lead.push(item);
                continue;
            }
            _ => list.push(item),
        }
        // 首选定下之后，让出首选的行紧跟着放回去。
        list.append(&mut off_lead);
        if list.len() >= page {
            list.append(&mut off_page);
        }
    }
    list.append(&mut off_lead);
    list.append(&mut off_page);
}

/// 固定位置和云、AI 行在 [`keep_off_first_page`] 之后才放回各自的位置，放的时候会把首屏的行挪走、后面的行依次前移，挪出首屏的行可能因此又落回首屏的最后几位。这里在那之后补一遍：首屏里还有要挪的行时，和首屏之后第一个可以上首屏的行（不挪、没有固定位置、不是云或 AI 行）对调，其余每一行都留在原位，用户固定的位置和云、AI 的席位不受影响。首选替补还排除表情、颜文字和混输日文；中文首选不拿混输英文补位，原首选是英文时仍可用普通英文替补。用户固定了位置的行本身也不挪。首屏里没有要挪的行时只做判断，不分配内存。
pub(crate) fn evict_after_positions(
    list: &mut [WordItem],
    page: usize,
    mut demotion: impl FnMut(&WordItem) -> Demotion,
) {
    let page = page.max(1);
    for index in 0..page.min(list.len()) {
        let item = &list[index];
        if item.fixed_position > 0 {
            continue;
        }
        let from = match demotion(item) {
            Demotion::Keep => continue,
            Demotion::OffLead if index > 0 => continue,
            Demotion::OffLead => 1,
            Demotion::OffPage => page,
        };
        let Some(tail) = list.get(from..) else {
            continue;
        };
        let replacement = tail.iter().position(|other| {
            other.fixed_position == 0
                && !other.source.takes_online_seat()
                // 中文首选的替补仍需遵守混输约束；纯英文首选可以用另一行英文补位。
                && (index > 0
                    || (!matches!(
                        other.source,
                        CandidateSource::Emoji | CandidateSource::Kaomoji | CandidateSource::MixedJapanese
                    ) && (other.source != CandidateSource::EnglishDictionary
                        || item.source == CandidateSource::EnglishDictionary)))
                && demotion(other) == Demotion::Keep
        });
        if let Some(offset) = replacement {
            list.swap(index, from + offset);
        }
    }
}

/// 词库给的中文行和词网格整句：用户自己的词（`UserDatabase`）、快捷短语、联系人、云和 AI 候选这些都不是共享词库给的，不管。
fn is_dictionary_text(source: CandidateSource) -> bool {
    matches!(
        source,
        CandidateSource::Database
            | CandidateSource::Generated
            | CandidateSource::Fallback
            | CandidateSource::NeuralKeyboard
            | CandidateSource::Collocation
    )
}

/// 这一行含 `vulgar` 表里的粗俗词（活动词库的 `sentence_excluded` 表，没有时是内嵌表，与拼整句同一张）。词网格拼出的整句按它的词查（`sentence_words`）：跨词边界的命中只在恰好由整词拼成时算，微信群 + 交流 不因 群交 被挪走；词库行按整个词按子串查，规则同词网格的边。
fn has_vulgar(item: &WordItem, vulgar: &OffensiveWords) -> bool {
    if item.sentence_words.is_empty() {
        vulgar.is_offensive(&item.word)
    } else {
        vulgar.is_offensive_sentence(&item.sentence_words, &item.word)
    }
}

/// 这一行含轻度粗口，按句和按词的区分同 [`has_vulgar`]。
fn has_mild_slang(item: &WordItem) -> bool {
    if item.sentence_words.is_empty() {
        is_mild_slang(&item.word)
    } else {
        is_mild_slang_sentence(&item.sentence_words, &item.word)
    }
}

/// 九键、14 键这类一个键几个字母的键盘：同一串码有许多种读法，粗俗词即使整段命中也不一定是用户要的词，所以粗俗词、轻度粗口和英文粗俗词一律挪出首屏。中文状态下的英文行在这一步之后才插进来，坐不坐第二位由 `english::takes_priority_slot` 管，这里的英文判断只对专用英文九键起作用。
pub(crate) fn grid_demotion(item: &WordItem, vulgar: &OffensiveWords) -> Demotion {
    let flagged = match item.source {
        CandidateSource::EnglishDictionary => is_offensive_english(&item.word),
        source if is_dictionary_text(source) => has_vulgar(item, vulgar) || has_mild_slang(item),
        _ => false,
    };
    if flagged {
        Demotion::OffPage
    } else {
        Demotion::Keep
    }
}

/// 26 键全拼、双拼：粗俗词（不含轻度粗口）是整段输入的完整拼写时（`exact`）只让出首选，其余情况（前缀补全、只盖住一部分输入的词、简拼、模糊音和纠错查出来的行）挪出首屏。混输的英文行不经过这里：英文粗俗词在 `CandidateQueries::mixed` 里就不坐优先位置，接在列表末尾。
pub(crate) fn typed_demotion(
    item: &WordItem,
    vulgar: &OffensiveWords,
    exact: impl Fn(&WordItem) -> bool,
) -> Demotion {
    if !is_dictionary_text(item.source) || !has_vulgar(item, vulgar) {
        Demotion::Keep
    } else if exact(item) {
        Demotion::OffLead
    } else {
        Demotion::OffPage
    }
}

/// 26 键上这一行是不是整段输入 `input` 的完整拼写：全拼是词库读音去掉分隔符等于输入，双拼是读音按方案编出的码等于输入。模糊音和纠错查出来的行不算，用户打的不是它的读音。其余方案一概不算。
pub(crate) fn spells_whole_input(
    item: &WordItem,
    input: &str,
    scheme: SchemeType,
    profile: &ShuangpinProfile,
) -> bool {
    if item.fuzzy || !item.corrected_from.is_empty() || item.canonical_pinyin.is_empty() {
        return false;
    }
    match scheme {
        SchemeType::Quanpin => same_spelling(&item.canonical_pinyin, input),
        SchemeType::Shuangpin => encode_pinyin(&item.canonical_pinyin, profile)
            .is_some_and(|code| same_spelling(&code, input)),
        _ => false,
    }
}

/// 两段拼写去掉音节分隔符 `'` 之后相同（ASCII 大小写不计）。
pub(crate) fn same_spelling(left: &str, right: &str) -> bool {
    left.bytes()
        .filter(|&byte| byte != b'\'')
        .map(|byte| byte.to_ascii_lowercase())
        .eq(right
            .bytes()
            .filter(|&byte| byte != b'\'')
            .map(|byte| byte.to_ascii_lowercase()))
}


