//! `T` mode (date_time_query.cpp, core-session.md §10.2): `rq`/`riqi`/`date`, `sj`/`shijian`/`time`, `xq`/`xingqi`/`week`, formatted from an injected local time. The lunar date comes from `lunar-lite` rather than the hand-typed 1900-2100 table.
//!
//! `nl`/`nongli`/`yinli` 是参考实现之外新增的农历关键词（#5952）：农历原本只排在 `rq` 列表最后一行，单独的关键词让它不用翻页就能选到。

use lunar_lite::{solar_to_lunar, SolarDate};
use time::{Date, Duration, Month, OffsetDateTime};

use crate::types::{CandidateSource, WordItem};

pub const RESULT_LIMIT: usize = 20;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct LocalDateTime {
    pub year: i32,
    pub month: u32,
    pub day: u32,
    /// 0 = Sunday.
    pub weekday: u32,
    pub hour: u32,
    pub minute: u32,
    pub second: u32,
}

/// 日期字段是否构成有效公历日期。
pub(crate) fn is_valid_calendar_date(year: i32, month: u32, day: u32) -> bool {
    calendar_date(year, month, day).is_some()
}

fn calendar_date(year: i32, month: u32, day: u32) -> Option<Date> {
    Date::from_calendar_date(
        year,
        Month::try_from(u8::try_from(month).ok()?).ok()?,
        u8::try_from(day).ok()?,
    )
    .ok()
}

pub(crate) const WEEKDAYS: [&str; 7] = [
    "星期日",
    "星期一",
    "星期二",
    "星期三",
    "星期四",
    "星期五",
    "星期六",
];
const SHORT_WEEKDAYS: [&str; 7] = ["周日", "周一", "周二", "周三", "周四", "周五", "周六"];
const ENGLISH_WEEKDAYS: [&str; 7] = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
const ENGLISH_FULL_WEEKDAYS: [&str; 7] = [
    "Sunday",
    "Monday",
    "Tuesday",
    "Wednesday",
    "Thursday",
    "Friday",
    "Saturday",
];
/// Year digits read one by one, with 〇 for zero.
const YEAR_DIGITS: [&str; 10] = ["〇", "一", "二", "三", "四", "五", "六", "七", "八", "九"];
/// Counting digits; zero is spelled by omission.
const NUMBER_DIGITS: [&str; 10] = ["", "一", "二", "三", "四", "五", "六", "七", "八", "九"];
const FINANCIAL_DIGITS: [&str; 10] = ["零", "壹", "贰", "叁", "肆", "伍", "陆", "柒", "捌", "玖"];
const STEMS: [&str; 10] = ["甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸"];
const BRANCHES: [&str; 12] = [
    "子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥",
];

/// The wall clock in the local offset, via `time`; zeros when the offset cannot be determined, as the reference did on a `localtime` failure.
#[cfg_attr(
    all(target_family = "wasm", target_os = "unknown", not(test)),
    expect(
        dead_code,
        reason = "wasm 上 `now_local` 会 panic，`Clock::default` 改读宿主注入的 UTC 时钟"
    )
)]
pub fn current_local_date_time() -> LocalDateTime {
    // A clock that cannot be read still yields well-formed rows (date_time_query.cpp:312-328), so there is nothing to report.
    let Ok(now) = OffsetDateTime::now_local() else {
        return LocalDateTime::default();
    };
    LocalDateTime {
        year: now.year(),
        month: u32::from(u8::from(now.month())),
        day: u32::from(now.day()),
        weekday: u32::from(now.weekday().number_days_from_sunday()),
        hour: u32::from(now.hour()),
        minute: u32::from(now.minute()),
        second: u32::from(now.second()),
    }
}

/// 生成行的权重为 `count - index`，最多 20 条；未知关键词没有候选。
pub fn query_date_time(keyword: &str, now: &LocalDateTime) -> Vec<WordItem> {
    query_date_time_with_limit(keyword, now, RESULT_LIMIT)
}

/// `query_date_time` with the reference's explicit limit; zero answers nothing.
pub fn query_date_time_with_limit(
    keyword: &str,
    now: &LocalDateTime,
    limit: usize,
) -> Vec<WordItem> {
    let texts = match keyword {
        "rq" | "riqi" | "date" => date_candidates_with_label("今天", now),
        "sj" | "shijian" | "time" => time_candidates(now),
        "xq" | "xingqi" | "week" => week_candidates(now),
        "nl" | "nongli" | "yinli" => lunar_candidates(now),
        "jidu" => quarter_candidates(now),
        "tianshu" => day_count_candidates(now),
        "daojishi" => countdown_candidates(now),
        "zhou" => week_count_candidates(now),
        "shengxiao" => zodiac_candidates(now),
        "shu" => zodiac_candidates(now),
        _ => match inline_date_time_keyword(|candidate| candidate == keyword) {
            Some((_, _, InlineDateTime::RelativeDay { label, days })) => {
                let Some(date) = relative_date(now, days) else {
                    return Vec::new();
                };
                date_candidates_with_label(label, &date)
            }
            Some((_, _, kind @ InlineDateTime::RelativeYear { .. })) => {
                inline_date_time_rows(kind, now)
            }
            _ => return Vec::new(),
        },
    };
    let count = texts.len().min(limit);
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

/// 拼音组字里直接给出的几种日期时间（#5952）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum InlineDateTime {
    Date,
    Time,
    Week,
    Lunar,
    RelativeDay { label: &'static str, days: i64 },
    RelativeYear { label: &'static str, years: i32 },
}

/// 拼音组字正好是这些全拼或简拼时，候选里接着锚定词给出当前的日期、时间、星期或农历：(关键词, 锚定词, 种类)。只认锚定词出现在候选里的情况，所以词库里没有这个词、或者它被别的读法挤出列表时什么都不加。
const INLINE_KEYWORDS: [(&str, &str, InlineDateTime); 19] = [
    ("riqi", "日期", InlineDateTime::Date),
    ("rq", "日期", InlineDateTime::Date),
    ("shijian", "时间", InlineDateTime::Time),
    ("sj", "时间", InlineDateTime::Time),
    ("xingqi", "星期", InlineDateTime::Week),
    ("xq", "星期", InlineDateTime::Week),
    ("nongli", "农历", InlineDateTime::Lunar),
    ("nl", "农历", InlineDateTime::Lunar),
    ("yinli", "阴历", InlineDateTime::Lunar),
    (
        "jintian",
        "今天",
        InlineDateTime::RelativeDay {
            label: "今天",
            days: 0,
        },
    ),
    (
        "zuotian",
        "昨天",
        InlineDateTime::RelativeDay {
            label: "昨天",
            days: -1,
        },
    ),
    (
        "qiantian",
        "前天",
        InlineDateTime::RelativeDay {
            label: "前天",
            days: -2,
        },
    ),
    (
        "mingtian",
        "明天",
        InlineDateTime::RelativeDay {
            label: "明天",
            days: 1,
        },
    ),
    (
        "houtian",
        "后天",
        InlineDateTime::RelativeDay {
            label: "后天",
            days: 2,
        },
    ),
    (
        "mingnian",
        "明年",
        InlineDateTime::RelativeYear {
            label: "明年",
            years: 1,
        },
    ),
    (
        "qunian",
        "去年",
        InlineDateTime::RelativeYear {
            label: "去年",
            years: -1,
        },
    ),
    (
        "jinnian",
        "今年",
        InlineDateTime::RelativeYear {
            label: "今年",
            years: 0,
        },
    ),
    (
        "lainian",
        "来年",
        InlineDateTime::RelativeYear {
            label: "来年",
            years: 1,
        },
    ),
    (
        "hounian",
        "后年",
        InlineDateTime::RelativeYear {
            label: "后年",
            years: 2,
        },
    ),
];

/// 第一个让 `spells` 认出的关键词、锚定词和种类；`spells` 判断组字（全拼字母或九宫格数字）是否拼出这个关键词。
pub(crate) fn inline_date_time_keyword(
    mut spells: impl FnMut(&str) -> bool,
) -> Option<(&'static str, &'static str, InlineDateTime)> {
    INLINE_KEYWORDS
        .iter()
        .find(|(keyword, _, _)| spells(keyword))
        .map(|&(keyword, anchor, kind)| (keyword, anchor, kind))
}

/// 混输里「📅日期」入口行的 `pinyin` 前缀（`date_time_query.cpp` 的 `kDateTimeMenuPrefix`）：入口不是要上屏的字，选中它把候选窗换成这一组的全部格式。
pub(crate) const MENU_PREFIX: &str = "menu:";

/// 入口文案与参考的 `date_time_menu_item` 一致：时间组用「🕒时间」、星期组用「📅星期」，其余（日期、农历）用「📅日期」。
fn menu_label(kind: InlineDateTime) -> &'static str {
    match kind {
        InlineDateTime::Time => "🕒时间",
        InlineDateTime::Week => "📅星期",
        _ => "📅日期",
    }
}

/// 入口用 `Fallback` 与 `menu:` 前缀区分：它是换页动作，不能被当成 `Generated` 整句读法降位。
pub(crate) fn is_date_time_menu_item(item: &WordItem) -> bool {
    item.source == CandidateSource::Fallback && item.pinyin.starts_with(MENU_PREFIX)
}

/// 入口行记住的关键词，选中时按它给出 `query_date_time` 的整组格式。
pub(crate) fn date_time_menu_keyword(item: &WordItem) -> &str {
    item.pinyin.strip_prefix(MENU_PREFIX).unwrap_or("")
}

/// 行内复用完整日期格式中的年月日、ISO 和带星期写法，再附三种相对日标签；年份只有一行。时间是时分、时分秒和上下午，星期有长短两种，农历换算失败时没有行。
pub(crate) fn inline_date_time_rows(kind: InlineDateTime, now: &LocalDateTime) -> Vec<String> {
    let LocalDateTime {
        hour,
        minute,
        second,
        ..
    } = *now;
    let weekday = weekday_index(now);
    match kind {
        InlineDateTime::Date => {
            let mut rows = inline_date_rows(now);
            if calendar_date(now.year, now.month, now.day).is_some() {
                rows.extend(relative_day_labels("今天", now));
            }
            rows
        }
        InlineDateTime::Time => {
            let hour12 = if hour % 12 == 0 { 12 } else { hour % 12 };
            let period = if hour < 12 { "上午" } else { "下午" };
            vec![
                format!("{hour:02}:{minute:02}"),
                format!("{hour:02}:{minute:02}:{second:02}"),
                format!("{period}{hour12}:{minute:02}"),
            ]
        }
        InlineDateTime::Week => vec![
            WEEKDAYS[weekday].to_owned(),
            SHORT_WEEKDAYS[weekday].to_owned(),
        ],
        InlineDateTime::Lunar => lunar_date(now).into_iter().collect(),
        InlineDateTime::RelativeDay { label, days } => {
            let Some(date) = relative_date(now, days) else {
                return Vec::new();
            };
            let mut rows = inline_date_rows(&date);
            rows.extend(relative_day_labels(label, &date));
            rows
        }
        InlineDateTime::RelativeYear { label, years } => {
            let Some(year) = calendar_date(now.year, now.month, now.day)
                .and_then(|date| date.year().checked_add(years))
                .filter(|&year| Date::from_calendar_date(year, Month::January, 1).is_ok())
            else {
                return Vec::new();
            };
            vec![format!("{label}({year}年)")]
        }
    }
}

fn inline_date_rows(now: &LocalDateTime) -> Vec<String> {
    let LocalDateTime {
        year, month, day, ..
    } = *now;
    vec![
        format!("{year}年{month}月{day}日"),
        format!("{year:04}-{month:02}-{day:02}"),
        format!("{year}年{month}月{day}日 {}", WEEKDAYS[weekday_index(now)]),
    ]
}

fn date_candidates_with_label(label: &str, now: &LocalDateTime) -> Vec<String> {
    let mut rows = date_candidates(now);
    if calendar_date(now.year, now.month, now.day).is_some() {
        rows.extend(relative_day_labels(label, now));
    }
    rows
}

fn relative_date(now: &LocalDateTime, days: i64) -> Option<LocalDateTime> {
    let date = calendar_date(now.year, now.month, now.day)?.checked_add(Duration::days(days))?;
    Some(LocalDateTime {
        year: date.year(),
        month: u32::from(u8::from(date.month())),
        day: u32::from(date.day()),
        weekday: u32::from(date.weekday().number_days_from_sunday()),
        ..*now
    })
}

fn relative_day_labels(label: &str, now: &LocalDateTime) -> [String; 3] {
    let date = format!("{}月{}日", now.month, now.day);
    let weekday = WEEKDAYS[weekday_index(now)];
    [
        format!("{label}({date})"),
        format!("{label}({weekday})"),
        format!("{label}({date} {weekday})"),
    ]
}

/// 把 `kind` 的几行接在第一个锚定词候选后面，`pinyin` 是选中它们时吃掉的整段组字。候选里没有锚定词时不加，也不读时钟。新加的行是 `Generated` 且没有规范读音，上屏时不进词库、不记个人上下文；列表里已有同样文字的行时挪那一行，不重复。
/// `menu_keyword` 给「📅日期」入口的关键词（`utility.date_time_menu`）：有行可跟时把入口放在第一行后面——锚定词在首位时正好是参考的第三位；一行都没有（农历换算不出来）时不放入口。入口的 `pinyin` 用 `menu:` 前缀记关键词而不是组字，选中它不会上屏。
pub(crate) fn insert_inline_date_time(
    candidates: &mut Vec<WordItem>,
    anchor: &str,
    kind: InlineDateTime,
    pinyin: &str,
    now: impl FnOnce() -> LocalDateTime,
    menu_keyword: Option<&str>,
) {
    let Some(position) = candidates.iter().position(|item| item.word == anchor) else {
        return;
    };
    let weight = candidates[position].weight;
    let mut at = position + 1;
    for text in inline_date_time_rows(kind, &now()) {
        match candidates.iter().position(|item| item.word == text) {
            // 词库里本来就有这一行（`xingqi` 下的 星期六）：已经排在锚定词前面就不动，在后面就挪上来，仍是词库行，选中照常调频。
            Some(existing) if existing < at => continue,
            Some(existing) => {
                let row = candidates.remove(existing);
                candidates.insert(at, row);
            }
            None => candidates.insert(
                at,
                WordItem::new(pinyin, text, weight, CandidateSource::Generated, ""),
            ),
        }
        at += 1;
    }
    if let Some(keyword) = menu_keyword
        .filter(|_| at > position + 1 && !matches!(kind, InlineDateTime::RelativeYear { .. }))
    {
        candidates.insert(
            position + 2,
            WordItem::new(
                format!("{MENU_PREFIX}{keyword}"),
                menu_label(kind),
                0,
                CandidateSource::Fallback,
                "",
            ),
        );
    }
}

fn weekday_index(now: &LocalDateTime) -> usize {
    now.weekday.min(6) as usize
}

fn date_candidates(now: &LocalDateTime) -> Vec<String> {
    let LocalDateTime {
        year,
        month,
        day,
        hour,
        minute,
        ..
    } = *now;
    let weekday = weekday_index(now);
    let mut results = vec![
        format!("{year}年{month}月{day}日"),
        format!("{year:04}-{month:02}-{day:02}"),
        format!("{year:04}/{month:02}/{day:02}"),
        format!("{year:04}.{month:02}.{day:02}"),
        format!("{year:04}{month:02}{day:02}"),
        format!("{:02}年{month}月{day}日", year.rem_euclid(100)),
        format!("{month}月{day}日"),
        format!("{month:02}-{day:02}"),
        format!("{month:02}{day:02}"),
        format!("{year}年{month}月{day}日 {}", WEEKDAYS[weekday]),
        format!("{month}月{day}日 {}", SHORT_WEEKDAYS[weekday]),
        format!(
            "{year:04}-{month:02}-{day:02} {}",
            ENGLISH_WEEKDAYS[weekday]
        ),
        format!("{year:04}-{month:02}-{day:02} {hour:02}:{minute:02}"),
        format!("{month}月{day}日 {hour:02}:{minute:02}"),
        format!(
            "{}年{}月{}日",
            year_digits(year.unsigned_abs()),
            chinese_number(month),
            chinese_number(day)
        ),
        format!(
            "{}年{}月{}日",
            financial_digits(year.unsigned_abs()),
            financial_number(month, matches!(month, 1 | 2 | 10)),
            financial_number(day, day < 10 || day.is_multiple_of(10))
        ),
    ];
    // A date the calendar cannot convert drops the row rather than showing a blank one that commits nothing (date_time_query.cpp:262-267).
    if let Some(lunar) = lunar_date(now) {
        results.push(lunar);
    }
    results
}

fn time_candidates(now: &LocalDateTime) -> Vec<String> {
    let LocalDateTime {
        year,
        month,
        day,
        hour,
        minute,
        second,
        ..
    } = *now;
    let hour12 = if hour % 12 == 0 { 12 } else { hour % 12 };
    let morning = hour < 12;
    let period = if morning { "上午" } else { "下午" };
    let meridiem_upper = if morning { "AM" } else { "PM" };
    let meridiem_lower = if morning { "am" } else { "pm" };
    let colloquial_hour = if hour12 == 2 {
        "两".to_owned()
    } else {
        chinese_number(hour12)
    };
    let colloquial_minutes = match minute {
        0 => String::new(),
        30 => "半".to_owned(),
        _ => format!("{}分", chinese_number(minute)),
    };
    vec![
        format!("{hour:02}:{minute:02}"),
        format!("{hour:02}:{minute:02}:{second:02}"),
        format!("{hour:02}{minute:02}"),
        format!("{hour:02}{minute:02}{second:02}"),
        format!("{period}{hour12}:{minute:02}"),
        format!("{period}{hour12}点{minute:02}分"),
        format!("{period}{colloquial_hour}点{colloquial_minutes}"),
        format!("{hour12}:{minute:02} {meridiem_upper}"),
        format!("{hour12}:{minute:02}{meridiem_lower}"),
        format!("{hour12:02}:{minute:02}:{second:02} {meridiem_upper}"),
        format!("{year:04}-{month:02}-{day:02} {hour:02}:{minute:02}:{second:02}"),
        format!("{year}年{month}月{day}日 {hour:02}:{minute:02}"),
        format!("{month}月{day}日 {period}{hour12}:{minute:02}"),
    ]
}

fn week_candidates(now: &LocalDateTime) -> Vec<String> {
    let weekday = weekday_index(now);
    let mut results = vec![WEEKDAYS[weekday].to_owned()];
    if weekday == 0 {
        results.push("星期天".to_owned());
    }
    results.push(ENGLISH_FULL_WEEKDAYS[weekday].to_owned());
    results.push(ENGLISH_WEEKDAYS[weekday].to_owned());
    results
}

fn quarter_candidates(now: &LocalDateTime) -> Vec<String> {
    [format!("{}年第{}季度", now.year, now.month.div_ceil(3))].into()
}

fn days_in_year(year: i32) -> u32 {
    Date::from_calendar_date(year, Month::December, 31)
        .map(|date| u32::from(date.ordinal()))
        .unwrap_or(365)
}

fn day_count_candidates(now: &LocalDateTime) -> Vec<String> {
    let Some(date) = calendar_date(now.year, now.month, now.day) else {
        return Vec::new();
    };
    let elapsed = u32::from(date.ordinal()).saturating_sub(1);
    let remaining = days_in_year(now.year).saturating_sub(elapsed);
    vec![format!("已过{elapsed}天/剩{remaining}天")]
}

fn countdown_candidates(now: &LocalDateTime) -> Vec<String> {
    day_count_candidates(now)
}

fn iso_weeks_in_year(year: i32) -> u8 {
    Date::from_calendar_date(year, Month::December, 28)
        .map(|date| date.iso_week())
        .unwrap_or(52)
}

fn week_count_candidates(now: &LocalDateTime) -> Vec<String> {
    let Some(date) = calendar_date(now.year, now.month, now.day) else {
        return Vec::new();
    };
    let elapsed = u32::from(date.iso_week()).saturating_sub(1);
    let iso_year = date.to_iso_week_date().0;
    let remaining = u32::from(iso_weeks_in_year(iso_year)).saturating_sub(elapsed);
    vec![format!("已过{elapsed}周/剩{remaining}周")]
}

/// 生肖跟农历年走，春节前仍是上一年的生肖（2026 年 1 月还是蛇年），与农历行的干支一致；农历换算不了的日期按公历年。
fn zodiac_candidates(now: &LocalDateTime) -> Vec<String> {
    const ZODIAC: [&str; 12] = [
        "鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪",
    ];
    let year = lunar_year(now).unwrap_or(now.year);
    vec![format!("{}年", ZODIAC[(year - 4).rem_euclid(12) as usize])]
}

/// 这一天所在的农历年；超出 lunar-lite 覆盖范围或日期不存在时为 `None`。
fn lunar_year(now: &LocalDateTime) -> Option<i32> {
    let lunar = solar_to_lunar(SolarDate {
        year: now.year,
        month: u8::try_from(now.month).ok()?,
        day: u8::try_from(now.day).ok()?,
    })
    .ok()?;
    Some(lunar.year)
}

/// 农历日期，再加带星期的两种写法；日历换算不了的日期（超出 lunar-lite 覆盖范围或零时钟）没有任何行，和 `rq` 列表丢掉农历行的做法一致。
fn lunar_candidates(now: &LocalDateTime) -> Vec<String> {
    let Some(lunar) = lunar_date(now) else {
        return Vec::new();
    };
    let weekday = weekday_index(now);
    let full = format!("{lunar} {}", WEEKDAYS[weekday]);
    let short = format!("{lunar} {}", SHORT_WEEKDAYS[weekday]);
    vec![lunar, full, short]
}

pub(crate) fn year_digits(value: u32) -> String {
    value
        .to_string()
        .bytes()
        .map(|digit| YEAR_DIGITS[usize::from(digit - b'0')])
        .collect()
}

/// 0 is the empty string, 10 is 十, 11-19 are 十X, other multiples of ten X十, the rest X十Y (date_time_query.cpp:58-78). Only month, day, hour and minute values reach it.
pub(crate) fn chinese_number(value: u32) -> String {
    let digit = |index: u32| NUMBER_DIGITS[index as usize];
    match value {
        0..=9 => digit(value).to_owned(),
        10 => "十".to_owned(),
        11..=19 => format!("十{}", digit(value - 10)),
        _ if value.is_multiple_of(10) => format!("{}十", digit(value / 10 % 10)),
        _ => format!("{}十{}", digit(value / 10 % 10), digit(value % 10)),
    }
}

/// 年份逐位写：贰零贰陆。
fn financial_digits(value: u32) -> String {
    value
        .to_string()
        .bytes()
        .map(|digit| FINANCIAL_DIGITS[usize::from(digit - b'0')])
        .collect()
}

/// 月、日按数位写出「拾」，拾前的「壹」不省略（壹拾贰，不是壹贰或拾贰）。`leading_zero` 是票据上为防止在前面添字而加的「零」（零壹拾月、零玖日）。
fn financial_number(value: u32, leading_zero: bool) -> String {
    let digit = |index: u32| FINANCIAL_DIGITS[index as usize];
    let mut text = String::new();
    if leading_zero {
        text.push_str(digit(0));
    }
    if value >= 10 {
        text.push_str(digit(value / 10 % 10));
        text.push('拾');
    }
    if value < 10 || !value.is_multiple_of(10) {
        text.push_str(digit(value % 10));
    }
    text
}

/// `<stem><branch>年[闰]<month>月<day>日` of the lunar year, or `None` outside what the calendar covers (lunar years 1850..=2150) or for an impossible date such as the zero clock.
pub(crate) fn lunar_date(now: &LocalDateTime) -> Option<String> {
    let solar = SolarDate {
        year: now.year,
        month: u8::try_from(now.month).ok()?,
        day: u8::try_from(now.day).ok()?,
    };
    let lunar = solar_to_lunar(solar).ok()?;
    let cycle = lunar.year - 4;
    Some(format!(
        "{}{}年{}{}月{}日",
        STEMS[cycle.rem_euclid(10) as usize],
        BRANCHES[cycle.rem_euclid(12) as usize],
        if lunar.is_leap_month { "闰" } else { "" },
        chinese_number(u32::from(lunar.month)),
        chinese_number(u32::from(lunar.day))
    ))
}




