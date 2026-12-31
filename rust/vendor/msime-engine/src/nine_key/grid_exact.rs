//! 全拼九键、14／18 键的滑动精确字母。组码串里的大写 ASCII 字母表示同一组里的一个精确小写字母（`KeyGrid::takes_exact_letters`）。全拼一个组码就是一个字母，所以精确字母只约束读法里同一位置的那个字母，音节在哪里分开与它无关。
//!
//! 标记留在组码串里，插入、删除、切分、锁定、部分选词和恢复都照旧搬动同一串字节。匹配只经过这里的几个小函数：`letters` 对精确码只给那一个字母（简拼、英文混入、左列的首字母随之收窄），`fits` 是逐字母的比对，拼写表按组码查找前先用 `group_codes` 把精确码换回整组码，再用 `marks_agree` 去掉精确位上字母不对的片段。没有精确码时这些都不改变原来的结果。决策见 `.agents/notes/implemented/feature/2026-11-08-grid-exact-swipe.md`。

use std::borrow::Cow;

use super::{KeyGrid, DIGIT_LIMIT};

const LETTERS: &str = "abcdefghijklmnopqrstuvwxyz";

impl KeyGrid {
    /// 收精确码的全拼网格：九键、14 键和 18 键。五笔 14 键共用 `FourteenKey`，由 `wubi::grid::representative` 拒收大写。
    fn quanpin_exact(self) -> bool {
        matches!(self, Self::NineKey | Self::FourteenKey | Self::EighteenKey)
    }

    /// 全拼网格上大写精确码代表的那一个小写字母；其他网格或整组码为 `None`。
    pub(super) fn exact_letter(self, code: u8) -> Option<&'static str> {
        if !self.quanpin_exact() || !code.is_ascii_uppercase() {
            return None;
        }
        let index = usize::from(code - b'A');
        LETTERS.get(index..=index)
    }

    /// 把 `typed` 里的精确码换回它那一组的整组码，给按组码建的拼写表查找用。没有精确码或不是全拼网格时为 `None`，调用方直接用 `typed`；有时写进栈上的 `buffer`，只有超过 `DIGIT_LIMIT` 的串才分配。
    pub(super) fn group_codes<'a>(
        self,
        typed: &str,
        buffer: &'a mut [u8; DIGIT_LIMIT],
    ) -> Option<Cow<'a, str>> {
        let keypad = self.keypad().filter(|_| self.quanpin_exact())?;
        if !typed.bytes().any(|byte| byte.is_ascii_uppercase()) {
            return None;
        }
        let group = |byte: u8| {
            if byte.is_ascii_uppercase() {
                keypad[usize::from(byte.to_ascii_lowercase() - b'a')]
            } else {
                byte
            }
        };
        if typed.len() > buffer.len() {
            return Some(Cow::Owned(
                typed.bytes().map(group).map(char::from).collect(),
            ));
        }
        for (slot, byte) in buffer.iter_mut().zip(typed.bytes()) {
            *slot = group(byte);
        }
        // 只把 ASCII 大写换成 ASCII 小写，其余字节原样，仍是合法 UTF-8。
        std::str::from_utf8(&buffer[..typed.len()])
            .ok()
            .map(Cow::Borrowed)
    }

    /// 锁定拼写时写回组码串的编码：拼写的整组码，已打的那几位上保留精确码，锁定后在拼写中间改字也不会把限定放宽回整组。双拼网格的编码由方案表给，照旧整段换成方案的编码。
    pub(super) fn locked_code(self, spelling: &str, typed: &str) -> String {
        let code = self.encode(spelling);
        if !self.quanpin_exact() {
            return code;
        }
        let mut bytes = code.into_bytes();
        for (byte, &mark) in bytes.iter_mut().zip(typed.as_bytes()) {
            if mark.is_ascii_uppercase() {
                *byte = mark;
            }
        }
        String::from_utf8(bytes).unwrap_or_default()
    }
}

/// 小写字母 `letter` 能不能由组码 `code` 打出：精确码只收它那一个字母，整组码收印在这一键上的字母。
pub(super) fn fits(keypad: &[u8; 26], letter: u8, code: u8) -> bool {
    if !letter.is_ascii_lowercase() {
        return false;
    }
    if code.is_ascii_uppercase() {
        letter == code.to_ascii_lowercase()
    } else {
        keypad[usize::from(letter - b'a')] == code
    }
}

/// 拼写片段在精确码那几位上是不是对应的字母；`typed` 是片段对应的那段原始组码（全拼一码一字母，比到较短的一方为止）。整组码那几位由按组码查表或比较保证。
pub(super) fn marks_agree(piece: &str, typed: &[u8]) -> bool {
    piece
        .bytes()
        .zip(typed)
        .all(|(letter, &code)| !code.is_ascii_uppercase() || letter == code.to_ascii_lowercase())
}


