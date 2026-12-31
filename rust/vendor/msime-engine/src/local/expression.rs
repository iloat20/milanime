//! `V` mode: an arithmetic expression evaluated by `exmex`, a number written out in Chinese numerals by `chinese-number`, a `YYYY.M.D` date, or a measurement converted to another unit (`3jin'g`, see `units`). Rows are computed on the key that changed the input and read nothing from disk; an input that is none of these (an operator still waiting for its operand) has no rows, so the session shows the raw text instead.
//!
//! Arithmetic follows the usual precedence: `^` first, then `*`, `/` and `%` left to right, then `+` and `-` left to right. exmex only has left-associative binary operators and signs that bind tighter than any of them, so the two inputs where that disagrees with written mathematics, a chained power (`2^3^2`) and a sign in front of a power (`-2^2`), get no rows rather than a disputed number; brackets make either one unambiguous.

use std::num::ParseFloatError;
use std::str::FromStr;

use chinese_number::{ChineseCase, ChineseCountMethod, ChineseVariant, NumberToChinese};
use exmex::{ops_factory, BinOp, Express, FlatEx, MakeOperators, Operator};
use rink_core::types::Numeric;
use time::{Date, Month};

use super::date_time::{chinese_number, lunar_date, year_digits, LocalDateTime, WEEKDAYS};
use super::units::query_units;
use crate::types::{CandidateSource, WordItem};

/// Digits and the arithmetic the mode spells with; letters are not part of it. A unit's letters are taken by the session only once a digit is in the input, and never change what a host sends as a character.
pub const SPELLING_SYMBOLS: &str = "0123456789+-*/.()%^";
/// No input produces more rows than one page of the nine-row Windows candidate window.
pub const RESULT_LIMIT: usize = 9;
/// Numbers from here on are not written out in Chinese numerals: past 万亿 the readings stop being something people write.
const CHINESE_NUMERAL_LIMIT: u64 = 1_000_000_000_000_000;
/// Fractional results are shown to this many significant digits, the most an f64 always carries, which hides binary rounding: 0.1+0.2 reads 0.3.
const SIGNIFICANT_DIGITS: usize = 15;
/// 2^53: integers below it are exact in an f64 and are shown in full.
const EXACT_INTEGER_LIMIT: f64 = 9_007_199_254_740_992.0;

/// 分子或分母超过这么多二进制位就改用 `f64` 继续算。它比 `f64` 的指数范围宽，所以能显示的结果不会因此变成无穷；同时限制了连续乘方的运算量。
const EXACT_BITS_LIMIT: usize = 4096;

/// 算式里的一个数。用户输入的是十进制小数，按有理数做加减乘除，相减时才不会把二进制舍入误差放大成看得见的尾数（`100.1-100` 是 0.1，而不是 0.0999999999999943）；开方这类没有有理结果的运算和过大的数才退回 `f64`。
#[derive(Clone, Debug)]
struct Exact(Numeric);

impl Default for Exact {
    fn default() -> Self {
        Self(Numeric::zero())
    }
}

impl FromStr for Exact {
    type Err = ParseFloatError;

    fn from_str(text: &str) -> Result<Self, Self::Err> {
        // 先让标准库判断写法是否合法，下面只需拆开已知合法的 `整数.小数`。
        let value: f64 = text.parse()?;
        let (integer, fraction) = text.split_once('.').unwrap_or((text, ""));
        let digits = |part: &str| part.bytes().all(|byte| byte.is_ascii_digit());
        if !digits(integer) || !digits(fraction) {
            return Ok(Self(Numeric::Float(value)));
        }
        let integer = if integer.is_empty() { "0" } else { integer };
        let fraction = (!fraction.is_empty()).then_some(fraction);
        Ok(Numeric::from_parts(integer, fraction, None)
            .map_or(Self(Numeric::Float(value)), Self::bounded))
    }
}

impl Exact {
    fn to_f64(&self) -> f64 {
        self.0.to_f64()
    }

    /// 有理数的分子、分母中较长一个的二进制位数；浮点数没有。
    fn bits(value: &Numeric) -> Option<usize> {
        match value {
            Numeric::Rational(ratio) => Some(
                ratio
                    .numer()
                    .size_in_base(2)
                    .max(ratio.denom().size_in_base(2)),
            ),
            Numeric::Float(_) => None,
        }
    }

    fn bounded(value: Numeric) -> Self {
        match Self::bits(&value) {
            Some(bits) if bits > EXACT_BITS_LIMIT => Self(Numeric::Float(value.to_f64())),
            _ => Self(value),
        }
    }

    fn combine(
        self,
        other: Self,
        exact: impl Fn(&Numeric, &Numeric) -> Numeric,
        float: impl Fn(f64, f64) -> f64,
    ) -> Self {
        if Self::bits(&self.0).is_some() && Self::bits(&other.0).is_some() {
            Self::bounded(exact(&self.0, &other.0))
        } else {
            Self(Numeric::Float(float(self.to_f64(), other.to_f64())))
        }
    }

    /// 除数为零时交给 `f64`，得到的无穷或 NaN 由 `evaluate` 滤掉；有理数除以零会 panic。
    fn divide(self, other: Self) -> Self {
        if other.to_f64() == 0.0 {
            return Self(Numeric::Float(self.to_f64() / 0.0));
        }
        self.combine(other, |a, b| a / b, |a, b| a / b)
    }

    /// 余数的符号跟随被除数，与 `f64` 的 `%` 相同。
    fn remainder(self, other: Self) -> Self {
        if other.to_f64() == 0.0 {
            return Self(Numeric::Float(f64::NAN));
        }
        self.combine(other, |a, b| a.div_rem(b).1, |a, b| a % b)
    }

    /// 指数是整数且结果不超过位数上限时精确计算，否则用 `f64`。
    fn pow(self, exponent: Self) -> Self {
        let exact = exponent
            .0
            .as_bigint()
            .and_then(|exponent| exponent.as_int())
            .and_then(|exponent| i32::try_from(exponent).ok())
            .filter(|exponent| {
                Self::bits(&self.0).is_some_and(|bits| {
                    bits.saturating_mul(exponent.unsigned_abs() as usize) <= EXACT_BITS_LIMIT
                }) && (*exponent >= 0 || self.to_f64() != 0.0)
            });
        match exact {
            Some(exponent) => Self::bounded(self.0.pow(exponent)),
            None => Self(Numeric::Float(self.to_f64().powf(exponent.to_f64()))),
        }
    }

    fn negate(self) -> Self {
        Self(-&self.0)
    }
}

// The default float operators minus the named functions and constants, which the mode cannot spell, plus `%` as the remainder. `*`, `/` and `%` share a priority, as do `+` and `-`, so each group evaluates left to right. None is marked commutative: exmex ranks a commutative operator between two literals above its own priority, which would compute `2*6%4` as `2*(6%4)`.
ops_factory!(
    ArithmeticOps,
    Exact,
    Operator::make_bin(
        "^",
        BinOp {
            apply: Exact::pow,
            prio: 4,
            is_commutative: false,
        }
    ),
    Operator::make_bin(
        "*",
        BinOp {
            apply: |a, b| a.combine(b, |a, b| a * b, |a, b| a * b),
            prio: 3,
            is_commutative: false,
        }
    ),
    Operator::make_bin(
        "/",
        BinOp {
            apply: |a, b| a.divide(b),
            prio: 3,
            is_commutative: false,
        }
    ),
    Operator::make_bin(
        "%",
        BinOp {
            apply: |a, b| a.remainder(b),
            prio: 3,
            is_commutative: false,
        }
    ),
    Operator::make_bin_unary(
        "+",
        BinOp {
            apply: |a, b| a.combine(b, |a, b| a + b, |a, b| a + b),
            prio: 1,
            is_commutative: false,
        },
        |a| a
    ),
    Operator::make_bin_unary(
        "-",
        BinOp {
            apply: |a, b| a.combine(b, |a, b| a - b, |a, b| a - b),
            prio: 1,
            is_commutative: false,
        },
        |a| a.negate()
    )
);

/// Generated rows for the input after `V`, weight `count - index`, at most `RESULT_LIMIT`.
pub fn query_expression(code: &str) -> Vec<WordItem> {
    if let Some(texts) = query_units(code) {
        return generated_rows(texts);
    }
    if code.is_empty()
        || !code
            .chars()
            .all(|character| SPELLING_SYMBOLS.contains(character))
    {
        return Vec::new();
    }
    let texts = if let Some(date) = parse_date(code) {
        date_rows(date)
    } else if code
        .bytes()
        .all(|byte| byte.is_ascii_digit() || byte == b'.')
    {
        number_rows(code)
    } else {
        expression_rows(code)
    };
    generated_rows(texts)
}

/// At most `RESULT_LIMIT` Generated rows, weight `count - index`.
fn generated_rows(texts: Vec<String>) -> Vec<WordItem> {
    let count = texts.len().min(RESULT_LIMIT);
    texts
        .into_iter()
        .take(count)
        .enumerate()
        .map(|(index, text)| {
            WordItem::new(
                "",
                text,
                (count - index) as i64,
                CandidateSource::Generated,
                "",
            )
        })
        .collect()
}

/// The result, the equation, and the amount in capitals when the result is one.
fn expression_rows(code: &str) -> Vec<String> {
    if power_is_disputed(code) {
        return Vec::new();
    }
    let Some(value) = evaluate(code) else {
        return Vec::new();
    };
    let Some(result) = format_number(value) else {
        return Vec::new();
    };
    let mut rows = vec![result.clone(), format!("{code}={result}")];
    rows.extend(amount_in_capitals(&result));
    rows
}

/// A chained power (`2^3^2`, which exmex reads left to right and mathematics right to left) or a sign in front of a power (`-2^2`, where exmex applies the sign first).
fn power_is_disputed(code: &str) -> bool {
    let bytes = code.as_bytes();
    // The end of the operand starting at `index` after any signs: a number or a bracketed group.
    let operand_end = |mut index: usize| {
        while matches!(bytes.get(index), Some(b'+' | b'-')) {
            index += 1;
        }
        if bytes.get(index) == Some(&b'(') {
            let mut depth = 0usize;
            while let Some(&byte) = bytes.get(index) {
                index += 1;
                match byte {
                    b'(' => depth += 1,
                    b')' => {
                        depth -= 1;
                        if depth == 0 {
                            break;
                        }
                    }
                    _ => {}
                }
            }
        } else {
            while bytes
                .get(index)
                .is_some_and(|byte| byte.is_ascii_digit() || *byte == b'.')
            {
                index += 1;
            }
        }
        index
    };
    bytes.iter().enumerate().any(|(index, &byte)| {
        let sign = byte == b'-'
            && (index == 0
                || matches!(
                    bytes[index - 1],
                    b'+' | b'-' | b'*' | b'/' | b'%' | b'^' | b'('
                ));
        (byte == b'^' || sign) && bytes.get(operand_end(index + 1)) == Some(&b'^')
    })
}

fn evaluate(code: &str) -> Option<f64> {
    let expression = FlatEx::<Exact, ArithmeticOps>::parse(code).ok()?;
    // The mode cannot spell a name, but a variable would make `eval` fail rather than answer anyway.
    if !expression.var_names().is_empty() {
        return None;
    }
    expression
        .eval(&[])
        .ok()
        .map(|value| value.to_f64())
        .filter(|value| value.is_finite())
}

/// An exact integer in full and anything else to `SIGNIFICANT_DIGITS` significant digits, positional between one millionth and 10^16 and in exponent form outside it; `None` for infinity and NaN.
pub(super) fn format_number(value: f64) -> Option<String> {
    if !value.is_finite() {
        return None;
    }
    let rounded: f64 = if value.fract() == 0.0 && value.abs() < EXACT_INTEGER_LIMIT {
        value
    } else {
        let text = format!("{value:.precision$e}", precision = SIGNIFICANT_DIGITS - 1);
        let rounded: f64 = text.parse().ok()?;
        // 有限极值的十进制舍入可能超过 f64 范围，直接保留文本，避免显示成无穷值。
        if !rounded.is_finite() {
            return Some(text);
        }
        rounded
    };
    // Adding zero turns -0 into 0, so 1-1 and -0 both read 0.
    let rounded = rounded + 0.0;
    let magnitude = rounded.abs();
    Some(if magnitude != 0.0 && !(1e-6..1e16).contains(&magnitude) {
        format!("{rounded:e}")
    } else {
        rounded.to_string()
    })
}

/// A plain number: lowercase, capitals and the amount for an integer; the reading with 点 and, for at most two decimals, the amount for a decimal.
fn number_rows(code: &str) -> Vec<String> {
    let (integer, fraction) = match code.split_once('.') {
        Some((integer, fraction)) => (integer, Some(fraction)),
        None => (code, None),
    };
    if integer.is_empty()
        || fraction.is_some_and(|fraction| fraction.is_empty() || fraction.contains('.'))
    {
        return Vec::new();
    }
    let Some(value) = integer
        .parse::<u64>()
        .ok()
        .filter(|value| *value < CHINESE_NUMERAL_LIMIT)
    else {
        return Vec::new();
    };
    let Some(lower) = chinese_integer(value, ChineseCase::Lower) else {
        return Vec::new();
    };
    let Some(fraction) = fraction else {
        let mut rows = vec![lower];
        rows.extend(chinese_integer(value, ChineseCase::Upper));
        rows.extend(amount_in_capitals(code));
        return rows;
    };
    let digits: Option<String> = fraction
        .bytes()
        .map(|digit| chinese_digit(digit - b'0', ChineseCase::Lower))
        .collect();
    let mut rows: Vec<String> = digits
        .map(|digits| format!("{lower}点{digits}"))
        .into_iter()
        .collect();
    rows.extend(amount_in_capitals(code));
    rows
}

/// 壹佰贰拾叁元整, 壹拾元零伍分, 伍角: the capitals written on invoices and cheques, for a non-negative plain number with at most two decimals below `CHINESE_NUMERAL_LIMIT`.
fn amount_in_capitals(number: &str) -> Option<String> {
    let (integer, fraction) = number.split_once('.').unwrap_or((number, ""));
    if integer.is_empty()
        || fraction.len() > 2
        || !integer.bytes().all(|byte| byte.is_ascii_digit())
        || !fraction.bytes().all(|byte| byte.is_ascii_digit())
    {
        return None;
    }
    let yuan = integer
        .parse::<u64>()
        .ok()
        .filter(|value| *value < CHINESE_NUMERAL_LIMIT)?;
    let mut digits = fraction.bytes().map(|digit| digit - b'0');
    let jiao = digits.next().unwrap_or(0);
    let fen = digits.next().unwrap_or(0);
    let mut text = String::new();
    if yuan > 0 || (jiao == 0 && fen == 0) {
        text.push_str(&chinese_integer(yuan, ChineseCase::Upper)?);
        text.push('元');
    }
    if jiao == 0 && fen == 0 {
        text.push('整');
        return Some(text);
    }
    if jiao > 0 {
        text.push_str(&chinese_digit(jiao, ChineseCase::Upper)?);
        text.push('角');
    } else if yuan > 0 {
        text.push('零');
    }
    if fen > 0 {
        text.push_str(&chinese_digit(fen, ChineseCase::Upper)?);
        text.push('分');
    }
    Some(text)
}

/// Capitals spell out the leading one of 10-19 (壹拾肆, not 拾肆), as amounts are written so that nothing can be added in front; everyday numerals drop it (十四). Counting is 中數, where 兆 is 10^16, so everything below `CHINESE_NUMERAL_LIMIT` reads in 万 and 亿 (一万亿, not 一兆) as amounts are written.
fn chinese_integer(value: u64, case: ChineseCase) -> Option<String> {
    let text = value
        .to_chinese(ChineseVariant::Simple, case, ChineseCountMethod::Middle)
        .ok()?;
    Some(if case == ChineseCase::Upper && text.starts_with('拾') {
        format!("壹{text}")
    } else {
        text
    })
}

fn chinese_digit(digit: u8, case: ChineseCase) -> Option<String> {
    digit.to_chinese_naive(ChineseVariant::Simple, case).ok()
}

/// `YYYY.M.D` naming a real day.
fn parse_date(code: &str) -> Option<Date> {
    let mut parts = code.split('.');
    let (year, month, day) = (parts.next()?, parts.next()?, parts.next()?);
    let digits = |part: &str, lengths: std::ops::RangeInclusive<usize>| {
        lengths.contains(&part.len()) && part.bytes().all(|byte| byte.is_ascii_digit())
    };
    if parts.next().is_some()
        || !digits(year, 4..=4)
        || !digits(month, 1..=2)
        || !digits(day, 1..=2)
    {
        return None;
    }
    let month = Month::try_from(month.parse::<u8>().ok()?).ok()?;
    Date::from_calendar_date(year.parse().ok()?, month, day.parse().ok()?).ok()
}

fn date_rows(date: Date) -> Vec<String> {
    let year = date.year();
    let month = u32::from(u8::from(date.month()));
    let day = u32::from(date.day());
    let weekday = WEEKDAYS[usize::from(date.weekday().number_days_from_sunday())];
    let mut rows = vec![
        format!("{year}年{month}月{day}日"),
        format!("{year:04}-{month:02}-{day:02}"),
        format!("{year}年{month}月{day}日 {weekday}"),
        format!(
            "{}年{}月{}日",
            year_digits(year.unsigned_abs()),
            chinese_number(month),
            chinese_number(day)
        ),
        weekday.to_owned(),
    ];
    // A date the lunar calendar does not cover drops the row, as the date/time mode does.
    rows.extend(lunar_date(&LocalDateTime {
        year,
        month,
        day,
        ..LocalDateTime::default()
    }));
    rows
}


