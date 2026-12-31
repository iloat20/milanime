//! The Dubeolsik (2-beolsik, KS X 5002) layout and the syllable automaton that composes its jamo into precomposed Hangul syllables (U+AC00..U+D7A3).
//!
//! Composition is a fold over the key letters of the text still being composed, so the state is fully described by those letters: Backspace drops the last letter and the fold runs again, which removes exactly one jamo keystroke (a compound vowel or final loses its second half first). Every syllable in the fold records the key index it starts at, so the scheme can hand every syllable but the last to the host and keep composing the last one.

/// One key of the layout: a consonant (as its Hangul Compatibility Jamo, U+3131..U+314E) or a vowel (as its jungseong index 0..=20).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Jamo {
    Consonant(char),
    Vowel(u8),
    /// 罗马字布局不使用的 ASCII 字母，作为原文直接输出。
    Literal(u8),
}

/// The initial consonants in jungseong-table order; the position is the choseong index.
const CHOSEONG: [char; 19] = [
    'ㄱ', 'ㄲ', 'ㄴ', 'ㄷ', 'ㄸ', 'ㄹ', 'ㅁ', 'ㅂ', 'ㅃ', 'ㅅ', 'ㅆ', 'ㅇ', 'ㅈ', 'ㅉ', 'ㅊ', 'ㅋ',
    'ㅌ', 'ㅍ', 'ㅎ',
];

/// The final consonants; the position plus one is the jongseong index (0 is "no final"). ㄸ, ㅃ and ㅉ never close a syllable.
const JONGSEONG: [char; 27] = [
    'ㄱ', 'ㄲ', 'ㄳ', 'ㄴ', 'ㄵ', 'ㄶ', 'ㄷ', 'ㄹ', 'ㄺ', 'ㄻ', 'ㄼ', 'ㄽ', 'ㄾ', 'ㄿ', 'ㅀ', 'ㅁ',
    'ㅂ', 'ㅄ', 'ㅅ', 'ㅆ', 'ㅇ', 'ㅈ', 'ㅊ', 'ㅋ', 'ㅌ', 'ㅍ', 'ㅎ',
];

/// Jungseong indices of the vowels the compound rules name.
const O: u8 = 8;
const U: u8 = 13;
const EU: u8 = 18;
const A: u8 = 0;
const AE: u8 = 1;
const EO: u8 = 4;
const E: u8 = 5;
const I: u8 = 20;

/// The first Hangul Compatibility Jamo vowel (ㅏ); the vowels follow in jungseong order.
const COMPATIBILITY_VOWEL_BASE: u32 = 0x314F;
const SYLLABLE_BASE: u32 = 0xAC00;

/// The jamo a key types. Shift gives the five double consonants and ㅒ ㅖ; every other shifted letter types its unshifted jamo, as on the standard layout.
pub fn jamo_for_key(key: u8) -> Option<Jamo> {
    let consonant = |jamo| Some(Jamo::Consonant(jamo));
    let vowel = |index| Some(Jamo::Vowel(index));
    match key {
        b'Q' => consonant('ㅃ'),
        b'W' => consonant('ㅉ'),
        b'E' => consonant('ㄸ'),
        b'R' => consonant('ㄲ'),
        b'T' => consonant('ㅆ'),
        b'O' => vowel(3),
        b'P' => vowel(7),
        b'A'..=b'Z' => jamo_for_key(key.to_ascii_lowercase()),
        b'q' => consonant('ㅂ'),
        b'w' => consonant('ㅈ'),
        b'e' => consonant('ㄷ'),
        b'r' => consonant('ㄱ'),
        b't' => consonant('ㅅ'),
        b'y' => vowel(12),
        b'u' => vowel(6),
        b'i' => vowel(2),
        b'o' => vowel(AE),
        b'p' => vowel(E),
        b'a' => consonant('ㅁ'),
        b's' => consonant('ㄴ'),
        b'd' => consonant('ㅇ'),
        b'f' => consonant('ㄹ'),
        b'g' => consonant('ㅎ'),
        b'h' => vowel(O),
        b'j' => vowel(EO),
        b'k' => vowel(A),
        b'l' => vowel(I),
        b'z' => consonant('ㅋ'),
        b'x' => consonant('ㅌ'),
        b'c' => consonant('ㅊ'),
        b'v' => consonant('ㅍ'),
        b'b' => vowel(17),
        b'n' => vowel(U),
        b'm' => vowel(EU),
        _ => None,
    }
}

/// ㅘ ㅙ ㅚ ㅝ ㅞ ㅟ ㅢ.
fn compound_vowel(first: u8, second: u8) -> Option<u8> {
    Some(match (first, second) {
        (O, A) => 9,
        (O, AE) => 10,
        (O, I) => 11,
        (U, EO) => 14,
        (U, E) => 15,
        (U, I) => 16,
        (EU, I) => 19,
        _ => return None,
    })
}

/// ㄳ ㄵ ㄶ ㄺ ㄻ ㄼ ㄽ ㄾ ㄿ ㅀ ㅄ.
fn compound_final(first: char, second: char) -> Option<char> {
    Some(match (first, second) {
        ('ㄱ', 'ㅅ') => 'ㄳ',
        ('ㄴ', 'ㅈ') => 'ㄵ',
        ('ㄴ', 'ㅎ') => 'ㄶ',
        ('ㄹ', 'ㄱ') => 'ㄺ',
        ('ㄹ', 'ㅁ') => 'ㄻ',
        ('ㄹ', 'ㅂ') => 'ㄼ',
        ('ㄹ', 'ㅅ') => 'ㄽ',
        ('ㄹ', 'ㅌ') => 'ㄾ',
        ('ㄹ', 'ㅍ') => 'ㄿ',
        ('ㄹ', 'ㅎ') => 'ㅀ',
        ('ㅂ', 'ㅅ') => 'ㅄ',
        _ => return None,
    })
}

fn choseong_index(consonant: char) -> Option<u32> {
    CHOSEONG
        .iter()
        .position(|&jamo| jamo == consonant)
        .map(|index| index as u32)
}

fn jongseong_index(consonant: char) -> Option<u32> {
    JONGSEONG
        .iter()
        .position(|&jamo| jamo == consonant)
        .map(|index| index as u32 + 1)
}

/// 合成中的一个音节：元音和尾辅音各最多两个分量，固定槽保留复合字母的拆分信息，尾辅音还记录其按键索引。
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub(super) struct Syllable {
    /// Key index of the syllable's first jamo.
    pub(super) start: usize,
    literal: Option<u8>,
    cho: Option<char>,
    jung: [u8; 2],
    jung_len: usize,
    jong: [(char, usize); 2],
    jong_len: usize,
}

impl Syllable {
    fn starting_at(start: usize) -> Self {
        Self {
            start,
            ..Self::default()
        }
    }

    fn is_empty(&self) -> bool {
        self.cho.is_none() && self.jung_len == 0
    }

    fn jung(&self) -> &[u8] {
        &self.jung[..self.jung_len]
    }

    fn push_jung(&mut self, vowel: u8) {
        assert!(self.jung_len < self.jung.len());
        self.jung[self.jung_len] = vowel;
        self.jung_len += 1;
    }

    fn jong(&self) -> &[(char, usize)] {
        &self.jong[..self.jong_len]
    }

    fn push_jong(&mut self, consonant: (char, usize)) {
        assert!(self.jong_len < self.jong.len());
        self.jong[self.jong_len] = consonant;
        self.jong_len += 1;
    }

    fn pop_jong(&mut self) -> Option<(char, usize)> {
        let last = self.jong_len.checked_sub(1)?;
        self.jong_len = last;
        Some(self.jong[last])
    }

    fn vowel(&self) -> Option<u8> {
        match self.jung() {
            [] => None,
            [single] => Some(*single),
            [first, second] => compound_vowel(*first, *second),
            _ => None,
        }
    }

    fn final_consonant(&self) -> Option<char> {
        match self.jong() {
            [] => None,
            [(single, _)] => Some(*single),
            [(first, _), (second, _)] => compound_final(*first, *second),
            _ => None,
        }
    }

    /// The precomposed syllable, or the standalone compatibility jamo when there is no initial or no vowel.
    pub(super) fn render(&self, output: &mut String) {
        if let Some(literal) = self.literal {
            output.push(char::from(literal));
            return;
        }
        let vowel = self.vowel();
        match (self.cho, vowel) {
            (Some(cho), Some(vowel)) => {
                let cho = choseong_index(cho).expect("only initials enter the initial slot");
                let jong = self
                    .final_consonant()
                    .and_then(jongseong_index)
                    .unwrap_or(0);
                let code = SYLLABLE_BASE + (cho * 21 + u32::from(vowel)) * 28 + jong;
                output.push(char::from_u32(code).expect("inside the Hangul Syllables block"));
            }
            (Some(cho), None) => output.push(cho),
            (None, Some(vowel)) => output.push(
                char::from_u32(COMPATIBILITY_VOWEL_BASE + u32::from(vowel))
                    .expect("inside the Hangul Compatibility Jamo block"),
            ),
            (None, None) => {}
        }
    }
}

/// 按原状态转移逐个发出已完成音节，返回最后的开放音节；非布局按键跳过。
fn fold_with(keys: &[u8], mut finished: impl FnMut(Syllable)) -> Option<Syllable> {
    fold_jamos_with(
        keys.iter()
            .enumerate()
            .filter_map(|(index, &key)| jamo_for_key(key).map(|jamo| (index, jamo))),
        |syllable, _| finished(syllable),
    )
}

/// 两种布局共用的字母组合转移；来源索引用于安全地保留尚可改写的原始按键。
pub(super) fn fold_jamos_with(
    jamos: impl IntoIterator<Item = (usize, Jamo)>,
    mut finished: impl FnMut(Syllable, usize),
) -> Option<Syllable> {
    let mut current = Syllable::starting_at(0);
    for (index, jamo) in jamos {
        match jamo {
            Jamo::Consonant(consonant) => {
                let takes_final = current.cho.is_some()
                    && current.jung_len != 0
                    && match current.jong() {
                        [] => jongseong_index(consonant).is_some(),
                        [(first, _)] => compound_final(*first, consonant).is_some(),
                        _ => false,
                    };
                if takes_final {
                    current.push_jong((consonant, index));
                } else if current.is_empty() {
                    current.start = index;
                    current.cho = Some(consonant);
                } else {
                    finished(
                        std::mem::replace(&mut current, Syllable::starting_at(index)),
                        index,
                    );
                    current.cho = Some(consonant);
                }
            }
            Jamo::Vowel(vowel) => {
                if let Some((moved, moved_at)) = current.pop_jong() {
                    // 尾辅音后接元音时，将最后一个辅音移作下一音节的首辅音：간+ㅏ → 가나，닭+ㅏ → 달가。
                    finished(
                        std::mem::replace(&mut current, Syllable::starting_at(moved_at)),
                        moved_at,
                    );
                    current.cho = Some(moved);
                    current.push_jung(vowel);
                } else if current.jung_len == 0 {
                    if current.is_empty() {
                        current.start = index;
                    }
                    current.push_jung(vowel);
                } else if current.jung_len == 1 && compound_vowel(current.jung[0], vowel).is_some()
                {
                    current.push_jung(vowel);
                } else {
                    finished(
                        std::mem::replace(&mut current, Syllable::starting_at(index)),
                        index,
                    );
                    current.push_jung(vowel);
                }
            }
            Jamo::Literal(literal) => {
                if !current.is_empty() {
                    finished(
                        std::mem::replace(&mut current, Syllable::starting_at(index + 1)),
                        index,
                    );
                }
                finished(
                    Syllable {
                        start: index,
                        literal: Some(literal),
                        ..Syllable::default()
                    },
                    index + 1,
                );
                current = Syllable::starting_at(index + 1);
            }
        }
    }
    (!current.is_empty()).then_some(current)
}

/// The Hangul text `keys` spell.
pub fn compose(keys: &str) -> String {
    let mut output = String::with_capacity(keys.len().saturating_mul(3));
    compose_into(keys, &mut output);
    output
}

/// 将合成的韩文写入已有字符串，保留宿主会话的容量。
pub fn compose_into(keys: &str, output: &mut String) {
    output.clear();
    output.reserve(keys.len().saturating_mul(3));
    if let Some(last) = fold_with(keys.as_bytes(), |syllable| syllable.render(output)) {
        last.render(output);
    }
}

/// 直接追加已完成的音节，保留原提交前缀，并返回仍可编辑的原按键切片。
pub(crate) fn split_finished_into<'a>(keys: &'a str, output: &mut String) -> &'a str {
    let mut reserved = false;
    let last = fold_with(keys.as_bytes(), |syllable| {
        if !reserved {
            output.reserve(keys.len().saturating_mul(3));
            reserved = true;
        }
        syllable.render(output);
    });
    last.map_or(keys, |syllable| &keys[syllable.start..])
}


