//! The syllable being typed: one optional bopomofo symbol per slot, filled by Dachen keys until a tone key completes it.

use super::layout::{self, Kind};

/// The untoned syllable under construction. Each slot holds at most one symbol; a key of a kind already present replaces it (libchewing's slot rule), so the order the keys were typed in does not matter.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct PendingSyllable {
    pub initial: Option<char>,
    pub medial: Option<char>,
    pub rime: Option<char>,
}

impl PendingSyllable {
    pub fn is_empty(&self) -> bool {
        self.initial.is_none() && self.medial.is_none() && self.rime.is_none()
    }

    /// Puts `symbol` in the slot of `kind`, replacing whatever was there.
    pub fn insert(&mut self, symbol: char, kind: Kind) {
        *self.slot(kind) = Some(symbol);
    }

    /// Removes the last filled slot in syllable order (rime, then medial, then initial). Returns whether anything was removed.
    pub fn pop(&mut self) -> bool {
        for kind in [Kind::Rime, Kind::Medial, Kind::Initial] {
            if self.slot(kind).take().is_some() {
                return true;
            }
        }
        false
    }

    pub fn clear(&mut self) {
        *self = Self::default();
    }

    /// The symbols in syllable order, e.g. `ㄋㄧ`.
    pub fn bopomofo(&self) -> String {
        self.symbols().collect()
    }

    /// The Dachen keys that spell the filled slots, in syllable order, e.g. `su` for `ㄋㄧ`.
    pub fn keys(&self) -> String {
        let mut keys = String::new();
        self.append_keys(&mut keys);
        keys
    }

    /// Appends the Dachen keys without allocating an intermediate string.
    pub(super) fn append_keys(&self, target: &mut String) {
        for symbol in self.symbols() {
            if let Some((key, _, _)) = layout::DACHEN
                .iter()
                .find(|(_, dachen_symbol, _)| *dachen_symbol == symbol)
            {
                target.push(char::from(*key));
            }
        }
    }

    /// `msime-zhuyin.db` 中的带调音节：符号后接调号（一声为空）。没有符号时返回 `None`，调号本身不是音节。
    pub fn toned(&self, mark: &str) -> Option<String> {
        if self.is_empty() {
            return None;
        }
        let capacity = self.symbols().map(char::len_utf8).sum::<usize>() + mark.len();
        let mut toned = String::with_capacity(capacity);
        toned.extend(self.symbols());
        toned.push_str(mark);
        Some(toned)
    }

    fn symbols(&self) -> impl Iterator<Item = char> {
        [self.initial, self.medial, self.rime].into_iter().flatten()
    }

    fn slot(&mut self, kind: Kind) -> &mut Option<char> {
        match kind {
            Kind::Initial => &mut self.initial,
            Kind::Medial => &mut self.medial,
            Kind::Rime => &mut self.rime,
        }
    }
}


