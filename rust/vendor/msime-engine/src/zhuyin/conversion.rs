//! Conversion of the completed syllables into text: a Viterbi pass over every way of cutting the sequence into dictionary words, with the spans the user pinned through the candidate list kept as chosen.

use crate::error::Result;
use crate::language_dictionary::LanguageEntry;

/// The most syllables a composition holds. A tone key that would complete one more first commits the leftmost converted word (libchewing's auto-shift).
pub const MAX_SYLLABLES: usize = 20;

/// Text covering the syllables `start..end`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Span {
    pub start: usize,
    pub end: usize,
    /// 这段文字在词库里的键：所用的带调音节以单个空格连接。九键下一个位置可能有多个读音，键说明转换实际用了哪一个。
    pub key: String,
    pub text: String,
}

impl Span {
    pub fn len(&self) -> usize {
        self.end - self.start
    }

    pub fn is_empty(&self) -> bool {
        self.start == self.end
    }

    pub fn overlaps(&self, start: usize, end: usize) -> bool {
        self.start < end && start < self.end
    }
}

/// How good a path is, compared field by field. Longer words come first: each span adds the square of its length (msime's own scoring), so one two-syllable word (4) beats two single characters (2) whatever their weights. Among paths with equally long words the summed entry weight decides.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
struct Score {
    length: u64,
    weight: i64,
}

impl Score {
    fn add(self, span_len: usize, weight: i64) -> Self {
        let span_len = span_len as u64;
        Self {
            length: self.length + span_len * span_len,
            weight: self.weight.saturating_add(weight),
        }
    }
}

/// 把 `count` 个音节转换成覆盖全部音节的最佳文字段序列。`best(start, end)` 返回音节 `start..end` 的最重词条及其键；`pins` 是互不重叠、必须原样出现的段，其他段不得跨过它们。没有词条的单个音节转换成 `fallback(i)` 给出的读音本身，所以总有一条路径。
pub fn convert(
    count: usize,
    pins: &[Span],
    mut best: impl FnMut(usize, usize) -> Result<Option<(String, LanguageEntry)>>,
    fallback: impl FnMut(usize) -> String,
) -> Result<Vec<Span>> {
    convert_filtered(
        count,
        pins,
        |start, end, can_improve| {
            Ok(match best(start, end)? {
                Some((key, entry)) if can_improve(entry.weight) => Lookup::Found(key, entry),
                Some(_) => Lookup::Rejected,
                None => Lookup::Missing,
            })
        },
        fallback,
    )
}

/// 被当前路径分数拒绝的词条仍然存在，不能把它当成缺失词条并生成单音节兜底。
pub(crate) enum Lookup {
    Missing,
    Rejected,
    Found(String, LanguageEntry),
}

/// 在词条借用期间调用 `can_improve(weight)`，只为能改善路径的词条取得所有权；查询顺序和错误传播与 `convert` 相同。
pub(crate) fn convert_filtered(
    count: usize,
    pins: &[Span],
    mut best: impl FnMut(usize, usize, &mut dyn FnMut(i64) -> bool) -> Result<Lookup>,
    mut fallback: impl FnMut(usize) -> String,
) -> Result<Vec<Span>> {
    // `paths[i]` 是转换前 `i` 个音节的最佳路径及结束它的那一段。
    // 组合长度内的路径表放在栈上，超长直接调用仍使用动态缓冲。
    let mut stack_paths = [const { None }; MAX_SYLLABLES + 1];
    let mut heap_paths;
    let paths: &mut [Option<(Score, Option<Span>)>] = if count <= MAX_SYLLABLES {
        &mut stack_paths[..=count]
    } else {
        heap_paths = vec![None; count + 1];
        &mut heap_paths
    };
    paths[0] = Some((
        Score {
            length: 0,
            weight: 0,
        },
        None,
    ));
    for start in 0..count {
        let Some((score, _)) = &paths[start] else {
            continue;
        };
        let score = *score;
        let pin = pins.iter().find(|pin| pin.start == start);
        if let Some(pin) = pin {
            consider_span(paths, score, pin.clone(), 0);
        } else {
            for end in start + 1..=count {
                if pins.iter().any(|pin| pin.overlaps(start, end)) {
                    break;
                }
                let (key, text, weight) = match best(start, end, &mut |weight| {
                    let arrival = score.add(end - start, weight);
                    paths[end]
                        .as_ref()
                        .is_none_or(|(current, _)| arrival > *current)
                })? {
                    Lookup::Found(key, entry) => (key, entry.text, entry.weight),
                    Lookup::Missing if end == start + 1 => {
                        let reading = fallback(start);
                        (reading.clone(), reading, 0)
                    }
                    Lookup::Missing | Lookup::Rejected => continue,
                };
                consider_span(
                    paths,
                    score,
                    Span {
                        start,
                        end,
                        key,
                        text,
                    },
                    weight,
                );
            }
        }
    }
    let mut spans = Vec::with_capacity(count);
    let mut end = count;
    while end > 0 {
        let span = paths[end]
            .as_mut()
            .and_then(|(_, span)| span.take())
            .expect("every position is reachable through single-syllable spans or pins");
        end = span.start;
        spans.push(span);
    }
    spans.reverse();
    Ok(spans)
}

fn consider_span(
    paths: &mut [Option<(Score, Option<Span>)>],
    score: Score,
    span: Span,
    weight: i64,
) {
    let arrival = score.add(span.len(), weight);
    let end = span.end;
    if paths[end]
        .as_ref()
        .is_none_or(|(current, _)| arrival > *current)
    {
        paths[end] = Some((arrival, Some(span)));
    }
}


