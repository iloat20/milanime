//! 用户自定义双拼方案：校验 [`ShuangpinCustomTable`]，把合法的表变成与内置方案同样的 `&'static ShuangpinProfile`，之后的切分、转换、辅助码和 `;` 键都走内置方案那一套，不另写一份解码。
//!
//! 合法的表按内容只留一份：同一张表反复校验、反复应用（每次偏好变更都会校验并重建 Engine）拿到的是同一个引用，只有第一次逐个检查编码；进程里只为用户实际用过的每一张不同的表各留一份（几 KB）。不合法的表不留任何东西。

use std::collections::HashSet;
use std::fmt;
use std::sync::{Mutex, MutexGuard, OnceLock, PoisonError};

use super::profile::{accepted_syllables, default_profile, profile};
use super::ShuangpinProfile;
use crate::diagnostics;
use crate::error::{EngineError, Result};
use crate::types::{ShuangpinCustomTable, ShuangpinProfileKind};

/// 自定义方案要给出键位的多字母声母；单字母声母固定在自己的字母键上。
pub const MULTI_LETTER_INITIALS: [&str; 3] = ["zh", "ch", "sh"];
/// 单字母声母。多字母声母不能放在这些键上：一个单键片段先按多字母声母读，放上去以后这个单字母声母就打不出来了。
const SINGLE_LETTER_INITIALS: &[u8] = b"bpmfdtnlgkhjqxrzcsyw";
/// 每个方案都要给出键位的 33 个韵母，与内置方案的韵母表相同（`builtin_profiles_use_the_same_units` 核对）。
pub const FINALS: [&str; 33] = [
    "a", "o", "e", "i", "u", "v", "ai", "ei", "ui", "ao", "ou", "iu", "ie", "ve", "ue", "an", "en",
    "in", "un", "ang", "eng", "ing", "ong", "ia", "ua", "uo", "uai", "ian", "uan", "iao", "iang",
    "uang", "iong",
];
/// 每个方案都要给出两键编码的 12 个零声母音节。
pub const ZERO_INITIALS: [&str; 12] = [
    "a", "ai", "an", "ang", "ao", "e", "ei", "en", "eng", "er", "o", "ou",
];

/// 表里的哪一部分。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CustomTablePart {
    Initials,
    Finals,
    ZeroInitials,
}

impl CustomTablePart {
    pub fn name(self) -> &'static str {
        match self {
            Self::Initials => "initials",
            Self::Finals => "finals",
            Self::ZeroInitials => "zero_initials",
        }
    }
}

/// 表为什么不能用。宿主可以按种类给出自己的提示文字，`Display` 是给日志看的英文。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CustomProfileError {
    /// 这一部分不认识的单位，例如 `initials` 里写了 `b`，`finals` 里写了 `iou`。
    UnknownUnit { part: CustomTablePart, unit: String },
    /// 同一个单位写了两次。
    DuplicateUnit { part: CustomTablePart, unit: String },
    /// 缺了这个单位的键位。
    MissingUnit {
        part: CustomTablePart,
        unit: &'static str,
    },
    /// 键不是这里允许的：声母和韵母是一个键，零声母是两个键；键是字母或 `;`，`;` 只能做韵母或零声母编码的第二个键（它只能接在奇数长度的片段之后）。
    InvalidKey {
        part: CustomTablePart,
        unit: String,
        key: String,
    },
    /// 多字母声母放在了单字母声母的键上，或两个多字母声母放在了同一个键上。
    InitialKeyTaken { unit: &'static str, key: String },
    /// 两个不同的音节解出了同一个两键编码。`code` 是这个编码，`first` 和 `second` 是这两个音节。
    AmbiguousCode {
        code: String,
        first: String,
        second: String,
    },
}

impl fmt::Display for CustomProfileError {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::UnknownUnit { part, unit } => {
                write!(formatter, "unknown {} unit {unit:?}", part.name())
            }
            Self::DuplicateUnit { part, unit } => {
                write!(formatter, "{} unit {unit:?} appears twice", part.name())
            }
            Self::MissingUnit { part, unit } => {
                write!(formatter, "{} unit {unit:?} has no key", part.name())
            }
            Self::InvalidKey { part, unit, key } => {
                write!(
                    formatter,
                    "{} unit {unit:?} has an invalid key {key:?}",
                    part.name()
                )
            }
            Self::InitialKeyTaken { unit, key } => {
                write!(formatter, "initial {unit:?} cannot take key {key:?}")
            }
            Self::AmbiguousCode {
                code,
                first,
                second,
            } => write!(
                formatter,
                "code {code:?} reads as both {first:?} and {second:?}"
            ),
        }
    }
}

impl std::error::Error for CustomProfileError {}

/// 规范化后的一张表：单位换成常量里的那个 `&'static str`，键转成小写，按常量的顺序排好。
struct Canonical {
    initials: Vec<(&'static str, String)>,
    finals: Vec<(&'static str, String)>,
    zero_initials: Vec<(&'static str, String)>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InitialText {
    Single(u8),
    Multi(&'static str),
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct DecodedSyllable {
    initial: InitialText,
    final_unit: &'static str,
}

impl DecodedSyllable {
    fn matches(self, text: &str) -> bool {
        match self.initial {
            InitialText::Single(key) => {
                text.as_bytes().first() == Some(&key) && text.get(1..) == Some(self.final_unit)
            }
            InitialText::Multi(initial) => text
                .strip_prefix(initial)
                .is_some_and(|rest| rest == self.final_unit),
        }
    }

    fn write_to(self, target: &mut String) {
        target.clear();
        match self.initial {
            InitialText::Single(key) => target.push(char::from(key)),
            InitialText::Multi(initial) => target.push_str(initial),
        }
        target.push_str(self.final_unit);
    }
}

/// 校验 `table`，合法时返回它对应的方案。同一张表（单位和键相同，顺序和键的大小写不论）总是返回同一个引用。
pub fn custom_profile(
    table: &ShuangpinCustomTable,
) -> Result<&'static ShuangpinProfile, CustomProfileError> {
    let canonical = canonicalize(table)?;
    let mut interned = interned();
    if let Some(found) = interned.iter().find(|profile| canonical.matches(profile)) {
        return Ok(found);
    }
    check_codes(&canonical)?;
    let profile: &'static ShuangpinProfile = Box::leak(Box::new(ShuangpinProfile {
        kind: ShuangpinProfileKind::Custom,
        initials: leak_pairs(canonical.initials),
        zero_initials: leak_pairs(canonical.zero_initials),
        finals: leak_pairs(canonical.finals),
    }));
    interned.push(profile);
    Ok(profile)
}

/// 会话用的双拼方案（`SessionOptions::shuangpin_profile` 与 `shuangpin_custom_profile`）。内置方案取内置的表；`Custom` 校验用户的表，没有表或表不合法时报 `INVALID_CUSTOM_SHUANGPIN_PROFILE`。`shuangpin_enabled` 为假（会话里没有双拼）时这份设置用不上，出错也按小鹤处理，免得一份只对双拼有意义的偏好让没有双拼的会话建不起来，与 `host::options::shuangpin_profile` 处理不合法的 ABI 值相同。
pub fn session_profile(
    kind: ShuangpinProfileKind,
    table: Option<&ShuangpinCustomTable>,
    shuangpin_enabled: bool,
) -> Result<&'static ShuangpinProfile> {
    if let Some(builtin) = profile(kind) {
        return Ok(builtin);
    }
    let resolved = match table {
        Some(table) => custom_profile(table).map_err(|error| error.to_string()),
        None => Err("no table".to_owned()),
    };
    match resolved {
        Ok(custom) => Ok(custom),
        Err(_) if !shuangpin_enabled => Ok(default_profile()),
        Err(reason) => Err(EngineError::invalid(format!(
            "{}: {reason}",
            diagnostics::INVALID_CUSTOM_SHUANGPIN_PROFILE
        ))),
    }
}

/// 只回答表能不能用。合法的表同样按内容留下一份，随后用它建会话（每次偏好变更都会先校验再重建）时直接复用，不再逐个编码检查一遍。
pub fn validate_custom_profile(table: &ShuangpinCustomTable) -> Result<(), CustomProfileError> {
    custom_profile(table).map(|_| ())
}

/// 与 [`validate_custom_profile`] 的结论相同，但什么也不留下：不进按内容去重的那份列表，也不 leak。给编辑中的表用，例如设置页每改一个键就问一次：编辑过程中的每一张合法的中间表都不是用户最后要用的那张，留下来就是永久泄漏，列表也越查越慢。真要用这张表建会话时把它交给 `SessionOptions::shuangpin_custom_profile`，会话按内容去重留下一份。
pub fn check_custom_profile(table: &ShuangpinCustomTable) -> Result<(), CustomProfileError> {
    check_codes(&canonicalize(table)?)
}

/// 内置方案写成自定义表的样子，用作编辑自定义方案的起点；`Custom` 没有内置的表，返回 `None`。单位按内置表里的顺序排列，顺序对表的含义没有影响。
pub fn builtin_table(kind: ShuangpinProfileKind) -> Option<ShuangpinCustomTable> {
    fn owned(pairs: &[(&str, &str)]) -> Vec<(String, String)> {
        pairs
            .iter()
            .map(|(unit, key)| ((*unit).to_owned(), (*key).to_owned()))
            .collect()
    }
    let source = profile(kind)?;
    Some(ShuangpinCustomTable {
        initials: owned(source.initials),
        finals: owned(source.finals),
        zero_initials: owned(source.zero_initials),
    })
}

/// 进程里按内容只留一份的合法方案（[`custom_profile`]）。
fn interned() -> MutexGuard<'static, Vec<&'static ShuangpinProfile>> {
    static INTERNED: OnceLock<Mutex<Vec<&'static ShuangpinProfile>>> = OnceLock::new();
    INTERNED
        .get_or_init(Mutex::default)
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
}

fn leak_pairs(pairs: Vec<(&'static str, String)>) -> &'static [(&'static str, &'static str)] {
    let leaked: Vec<(&'static str, &'static str)> = pairs
        .into_iter()
        .map(|(unit, key)| (unit, &*Box::leak(key.into_boxed_str())))
        .collect();
    Box::leak(leaked.into_boxed_slice())
}

impl Canonical {
    fn matches(&self, profile: &ShuangpinProfile) -> bool {
        fn same(left: &[(&'static str, String)], right: &[(&str, &str)]) -> bool {
            left.len() == right.len()
                && left.iter().all(|(unit, key)| {
                    right
                        .iter()
                        .any(|(other_unit, other_key)| unit == other_unit && key == other_key)
                })
        }
        same(&self.initials, profile.initials)
            && same(&self.finals, profile.finals)
            && same(&self.zero_initials, profile.zero_initials)
    }

    /// 单键片段读作的声母：多字母声母的键读作那个声母，其余就是这个字母本身（与 `utils::initial_for_key` 相同）。
    fn initial_for_key(&self, key: u8) -> InitialText {
        self.initials
            .iter()
            .find(|(_, mapped)| mapped.as_bytes() == [key])
            .map_or(InitialText::Single(key), |(unit, _)| {
                InitialText::Multi(unit)
            })
    }

    /// 声母键加韵母键解出的音节，与 `utils::cvt_single_sp_to_pinyin` 跳过零声母表之后的那一步相同；同一个编码解出两个不同的音节时报错。
    /// `buffer` 是拼音节用的临时存储，逐个编码复用。
    fn decode_pair(
        &self,
        first: u8,
        second: u8,
        buffer: &mut String,
    ) -> Result<Option<DecodedSyllable>, CustomProfileError> {
        let accepted = accepted_syllables();
        let mut found: Option<DecodedSyllable> = None;
        let initial = self.initial_for_key(first);
        for (unit, _) in self
            .finals
            .iter()
            .filter(|(_, key)| key.as_bytes() == [second])
        {
            buffer.clear();
            match initial {
                InitialText::Single(key) => buffer.push(char::from(key)),
                InitialText::Multi(unit) => buffer.push_str(unit),
            }
            let normalized = if *unit == "v"
                && matches!(initial, InitialText::Single(b'j' | b'q' | b'x' | b'y'))
            {
                "u"
            } else {
                unit
            };
            buffer.push_str(normalized);
            if !accepted.contains(buffer.as_str()) {
                continue;
            }
            let decoded = DecodedSyllable {
                initial,
                final_unit: normalized,
            };
            match &found {
                Some(previous) if *previous != decoded => {
                    let mut previous_text = String::with_capacity(8);
                    previous.write_to(&mut previous_text);
                    return Err(CustomProfileError::AmbiguousCode {
                        code: code_text(first, second),
                        first: previous_text,
                        second: buffer.clone(),
                    });
                }
                Some(_) => {}
                None => found = Some(decoded),
            }
        }
        Ok(found)
    }
}

fn code_text(first: u8, second: u8) -> String {
    [char::from(first), char::from(second)].iter().collect()
}

fn canonicalize(table: &ShuangpinCustomTable) -> Result<Canonical, CustomProfileError> {
    Ok(Canonical {
        initials: canonical_part(
            CustomTablePart::Initials,
            &table.initials,
            &MULTI_LETTER_INITIALS,
        )?,
        finals: canonical_part(CustomTablePart::Finals, &table.finals, &FINALS)?,
        zero_initials: canonical_part(
            CustomTablePart::ZeroInitials,
            &table.zero_initials,
            &ZERO_INITIALS,
        )?,
    })
}

fn canonical_part(
    part: CustomTablePart,
    entries: &[(String, String)],
    units: &[&'static str],
) -> Result<Vec<(&'static str, String)>, CustomProfileError> {
    let mut keys: Vec<Option<String>> = vec![None; units.len()];
    for (unit, key) in entries {
        let Some(index) = units.iter().position(|known| known == unit) else {
            return Err(CustomProfileError::UnknownUnit {
                part,
                unit: unit.clone(),
            });
        };
        if keys[index].is_some() {
            return Err(CustomProfileError::DuplicateUnit {
                part,
                unit: unit.clone(),
            });
        }
        let key = key.to_ascii_lowercase();
        if !key_is_valid(part, key.as_bytes()) {
            return Err(CustomProfileError::InvalidKey {
                part,
                unit: unit.clone(),
                key,
            });
        }
        keys[index] = Some(key);
    }
    units
        .iter()
        .zip(keys)
        .map(|(unit, key)| {
            key.map(|key| (*unit, key))
                .ok_or(CustomProfileError::MissingUnit { part, unit })
        })
        .collect()
}

/// `;` 只能做一个音节的第二个键：方案只在奇数长度的片段之后接受它（`ShuangpinScheme::accepts_ing_key`）。
fn key_is_valid(part: CustomTablePart, key: &[u8]) -> bool {
    match (part, key) {
        (CustomTablePart::Initials, [key]) => key.is_ascii_lowercase(),
        (CustomTablePart::Finals, [key]) => key.is_ascii_lowercase() || *key == b';',
        (CustomTablePart::ZeroInitials, [first, second]) => {
            first.is_ascii_lowercase() && (second.is_ascii_lowercase() || *second == b';')
        }
        _ => false,
    }
}

fn check_codes(canonical: &Canonical) -> Result<(), CustomProfileError> {
    // 内置手心表原样复制为自定义表时，继承其 `dk` 的 `dia`/`den` 同码例外。
    let inherited_shoudao = canonical.matches(profile(ShuangpinProfileKind::Shoudao).unwrap());
    let mut initial_keys: HashSet<u8> = HashSet::new();
    for (unit, key) in &canonical.initials {
        let byte = key.as_bytes()[0];
        if SINGLE_LETTER_INITIALS.contains(&byte) || !initial_keys.insert(byte) {
            return Err(CustomProfileError::InitialKeyTaken {
                unit,
                key: key.clone(),
            });
        }
    }
    let mut final_keys: Vec<u8> = canonical
        .finals
        .iter()
        .map(|(_, key)| key.as_bytes()[0])
        .collect();
    final_keys.sort_unstable();
    final_keys.dedup();
    let mut buffer = String::with_capacity(8);
    for first in b'a'..=b'z' {
        for &second in &final_keys {
            match canonical.decode_pair(first, second, &mut buffer) {
                Err(CustomProfileError::AmbiguousCode {
                    code,
                    first,
                    second,
                }) if inherited_shoudao && code == "dk" && first == "den" && second == "dia" => {}
                result => {
                    result?;
                }
            }
        }
    }
    let mut zero_codes: Vec<(&str, &str)> = Vec::with_capacity(canonical.zero_initials.len());
    for (syllable, code) in &canonical.zero_initials {
        // 零声母表先于声母加韵母查（`cvt_single_sp_to_pinyin`），编码一旦被别的音节用掉，那个音节就再也打不出来。
        if let Some((other, _)) = zero_codes.iter().find(|(_, used)| used == code) {
            return Err(CustomProfileError::AmbiguousCode {
                code: code.clone(),
                first: (*other).to_owned(),
                second: (*syllable).to_owned(),
            });
        }
        let bytes = code.as_bytes();
        if let Some(decoded) = canonical.decode_pair(bytes[0], bytes[1], &mut buffer)? {
            if !decoded.matches(syllable) {
                return Err(CustomProfileError::AmbiguousCode {
                    code: code.clone(),
                    first: buffer.clone(),
                    second: (*syllable).to_owned(),
                });
            }
        }
        zero_codes.push((syllable, code));
    }
    Ok(())
}


