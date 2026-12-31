//! 日文句子转换矩阵（schemes-lang.md §5.6、`japanese_matrix_search.cpp`）：每个读音位置保留前八条路径，按词条跨度扩展，并以未知假名回退保证可达；物理行滚动复用。

use super::decoder::JapaneseDictionary;
use super::romaji::{kana_for_romaji_prefix_view, RomajiConversion};

pub const MAX_NODES_PER_ROW: usize = 8;
pub const MAX_LEMMA_MORA: usize = 16;
pub const UNKNOWN_KANA_COST: i32 = 12_000;

fn join_text(first: &str, second: &str) -> String {
    let mut text = String::with_capacity(first.len() + second.len());
    text.push_str(first);
    text.push_str(second);
    text
}

/// A converted text and its cost (sentence cost or lemma word cost).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct JapaneseConversion {
    pub text: String,
    pub cost: i64,
}

#[derive(Debug, Clone)]
struct Node {
    text: String,
    cost: i64,
    right_id: u16,
}

/// Unique by text, never empty, at most `limit`.
struct Output {
    items: Vec<JapaneseConversion>,
    limit: usize,
}

impl Output {
    fn accepts(&self, text: &str) -> bool {
        // 输出页很小，扫描已有词面去重，避免另建字符串集合。
        !text.is_empty() && !self.full() && !self.items.iter().any(|item| item.text == text)
    }

    fn push(&mut self, text: &str, cost: i64) {
        if !self.accepts(text) {
            return;
        }
        self.items.push(JapaneseConversion {
            text: text.to_owned(),
            cost,
        });
    }

    fn push_owned(&mut self, text: String, cost: i64) {
        if self.accepts(&text) {
            self.items.push(JapaneseConversion { text, cost });
        }
    }

    fn full(&self) -> bool {
        self.items.len() >= self.limit
    }
}

/// 行未超限时保留插入顺序，首次超限后按成本稳定维护前八项。
#[derive(Default)]
struct Row {
    nodes: Vec<Node>,
    ranked: bool,
}

impl Row {
    fn new() -> Self {
        Self {
            nodes: Vec::with_capacity(MAX_NODES_PER_ROW),
            ranked: false,
        }
    }

    fn extend(&mut self, prefix: &str, suffix: &str, cost: i64, right_id: u16) {
        if self.nodes.len() < MAX_NODES_PER_ROW {
            self.nodes.push(Node {
                text: join_text(prefix, suffix),
                cost,
                right_id,
            });
            return;
        }
        if !self.ranked {
            // 第九项即使败选，原批量截断也会把已有八项稳定排序。
            self.nodes.sort_by_key(|node| node.cost);
            self.ranked = true;
        }
        if cost >= self.nodes.last().expect("full row").cost {
            return;
        }
        self.nodes.pop();
        // 后到的同分项排在既有项之后，保留原稳定排序的优先级。
        let index = self.nodes.partition_point(|node| node.cost <= cost);
        self.nodes.insert(
            index,
            Node {
                text: join_text(prefix, suffix),
                cost,
                right_id,
            },
        );
    }
}

/// 测试冷查询与历史对照的拥有型入口：最佳句子、待定补全、其余末行和最长前缀词条，按文本去重。
#[cfg(test)]
pub fn search_converted(
    dictionary: &JapaneseDictionary,
    conversion: &RomajiConversion,
    limit: usize,
) -> Vec<JapaneseConversion> {
    search_with_output(
        dictionary,
        conversion,
        Output {
            items: Vec::with_capacity(limit),
            limit,
        },
    )
}

/// 先释放旧结果文本，再复用结果向量；排序、去重与限额仍由同一搜索核心处理。
pub(crate) fn search_converted_into(
    dictionary: &JapaneseDictionary,
    conversion: &RomajiConversion,
    limit: usize,
    destination: &mut Vec<JapaneseConversion>,
) {
    destination.clear();
    destination.reserve(limit);
    *destination = search_with_output(
        dictionary,
        conversion,
        Output {
            items: std::mem::take(destination),
            limit,
        },
    );
}

fn search_with_output(
    dictionary: &JapaneseDictionary,
    conversion: &RomajiConversion,
    mut output: Output,
) -> Vec<JapaneseConversion> {
    let reading = conversion.hiragana.as_str();
    let pending = conversion.pending.as_str();
    let limit = output.limit;
    if limit == 0 {
        return output.items;
    }
    let pending_kana = kana_for_romaji_prefix_view(pending);
    if reading.is_empty() {
        for kana in pending_kana {
            dictionary.for_each_prefix_lemma_view(kana, 24, |lemma| {
                output.push(lemma.surface, i64::from(lemma.word_cost));
            });
            if output.full() {
                return output.items;
            }
        }
        return output.items;
    }

    let mora_count = reading.chars().count();
    let mut next_boundaries = reading
        .char_indices()
        .map(|(index, character)| index + character.len_utf8());
    let mut boundaries = [0; MAX_LEMMA_MORA + 1];
    for boundary in boundaries.iter_mut().skip(1).take(mora_count) {
        *boundary = next_boundaries.next().expect("计数读音边界");
    }
    let mut rows: Vec<Row> = (0..=mora_count.min(MAX_LEMMA_MORA))
        .map(|_| Row::new())
        .collect();
    rows[0].nodes.push(Node {
        text: String::new(),
        cost: 0,
        right_id: 0,
    });

    for start in 0..mora_count {
        let slot = start % (MAX_LEMMA_MORA + 1);
        let start_byte = boundaries[slot];
        // 当前字节位置已保存；最大跨度内的目标都不使用当前槽，提前补下一轮边界。
        if mora_count - start > MAX_LEMMA_MORA {
            boundaries[slot] = next_boundaries.next().expect("计数读音边界");
        }
        if rows[slot].nodes.is_empty() {
            continue;
        }
        let mut previous_row = std::mem::take(&mut rows[slot]);
        let max_end = mora_count.min(start + MAX_LEMMA_MORA);
        for end in start + 1..=max_end {
            let end_slot = end % (MAX_LEMMA_MORA + 1);
            let key = &reading[start_byte..boundaries[end_slot]];
            let target = &mut rows[end_slot];
            dictionary.for_each_exact_lemma_view(key, 24, |lemma| {
                for previous in &previous_row.nodes {
                    let cost = previous.cost
                        + i64::from(lemma.word_cost)
                        + i64::from(dictionary.connection_cost(previous.right_id, lemma.left_id));
                    target.extend(&previous.text, lemma.surface, cost, lemma.right_id);
                }
            });
        }

        let next_slot = (start + 1) % (MAX_LEMMA_MORA + 1);
        let kana = &reading[start_byte..boundaries[next_slot]];
        let target = &mut rows[next_slot];
        for previous in &previous_row.nodes {
            target.extend(
                &previous.text,
                kana,
                previous.cost + i64::from(UNKNOWN_KANA_COST),
                0,
            );
        }

        // 窗口多于最大跨度，当前槽与所有目标槽独立；扩展完立即释放前驱文本。
        if mora_count - start > MAX_LEMMA_MORA {
            previous_row.nodes.clear();
            previous_row.ranked = false;
            rows[slot] = previous_row;
        }
        // 尾部不再使用的槽直接析构，避免留住节点缓冲抬高峰值。
    }

    let mut finals = std::mem::take(&mut rows[mora_count % (MAX_LEMMA_MORA + 1)]).nodes;
    for node in &mut finals {
        node.cost += i64::from(dictionary.connection_cost(node.right_id, 0));
    }
    finals.sort_by_key(|node| node.cost);
    let mut finals = finals.into_iter();
    if let Some(best) = finals.next() {
        output.push_owned(best.text, best.cost);
    }

    if !pending.is_empty() {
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
            let mut key = String::with_capacity(reading.len() + suffix_capacity);
            key.push_str(reading);
            for kana in pending_kana {
                // 只替换假名后缀，容量覆盖最长后缀，避免循环中扩容。
                key.truncate(reading.len());
                key.push_str(kana);
                dictionary.for_each_exact_lemma_view(&key, 16, |lemma| {
                    output.push(lemma.surface, i64::from(lemma.word_cost));
                });
            }
        }
        dictionary.for_each_continuing_lemma_view(reading, pending_kana, 48, |lemma| {
            output.push(lemma.surface, i64::from(lemma.word_cost));
        });
    }

    for node in finals {
        output.push_owned(node.text, node.cost);
    }

    // 矩阵窗口已覆盖早期位置；前缀从原读音末尾反向遍历，页满时不再解码。
    let mut prefixes = reading.char_indices();
    while !output.full() {
        let Some((start, character)) = prefixes.next_back() else {
            break;
        };
        let end = start + character.len_utf8();
        dictionary.for_each_exact_lemma_view(&reading[..end], 16, |lemma| {
            output.push(lemma.surface, i64::from(lemma.word_cost));
        });
    }
    output.items
}

/// 整段读音的最佳路径，外加这条路径上有几个假名是靠未知假名回退（`UNKNOWN_KANA_COST`）拼上的。
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct BestPath {
    pub text: String,
    pub cost: i64,
    pub unknown_kana: usize,
    /// 读音的假名个数（按字符数）。
    pub kana: usize,
}

#[derive(Debug, Clone)]
struct PathNode {
    text: String,
    cost: i64,
    right_id: u16,
    unknown_kana: usize,
}

/// 与 `Row` 同一条保留规则：未满八条时按插入顺序，第一次超限后按成本稳定地留前八条。
#[derive(Default)]
struct PathRow {
    nodes: Vec<PathNode>,
    ranked: bool,
}

impl PathRow {
    fn extend(
        &mut self,
        previous: &PathNode,
        suffix: &str,
        cost: i64,
        right_id: u16,
        unknown: bool,
    ) {
        let node = || PathNode {
            text: join_text(&previous.text, suffix),
            cost,
            right_id,
            unknown_kana: previous.unknown_kana + usize::from(unknown),
        };
        if self.nodes.len() < MAX_NODES_PER_ROW {
            self.nodes.push(node());
            return;
        }
        if !self.ranked {
            self.nodes.sort_by_key(|node| node.cost);
            self.ranked = true;
        }
        if cost >= self.nodes.last().expect("full row").cost {
            return;
        }
        self.nodes.pop();
        let index = self.nodes.partition_point(|node| node.cost <= cost);
        self.nodes.insert(index, node());
    }
}

/// 日文混输判断一串罗马字像不像日文用的最佳整句：和 `search_converted_into` 的第一项是同一条路径（同样的词条跨度、每个位置留前八条、同样的成本和先后），只是每个节点多记了未知假名的个数。不出候选列表，所以不滚动复用行、不做前缀补全；读音为空时答 `None`。
pub(crate) fn best_path(dictionary: &JapaneseDictionary, reading: &str) -> Option<BestPath> {
    if reading.is_empty() {
        return None;
    }
    let mut boundaries = Vec::with_capacity(reading.len() + 1);
    boundaries.push(0);
    boundaries.extend(
        reading
            .char_indices()
            .map(|(index, character)| index + character.len_utf8()),
    );
    let mora_count = boundaries.len() - 1;
    let mut rows: Vec<PathRow> = (0..=mora_count).map(|_| PathRow::default()).collect();
    rows[0].nodes.push(PathNode {
        text: String::new(),
        cost: 0,
        right_id: 0,
        unknown_kana: 0,
    });
    for start in 0..mora_count {
        let previous_row = std::mem::take(&mut rows[start]);
        if previous_row.nodes.is_empty() {
            continue;
        }
        for end in start + 1..=mora_count.min(start + MAX_LEMMA_MORA) {
            let key = &reading[boundaries[start]..boundaries[end]];
            let target = &mut rows[end];
            dictionary.for_each_exact_lemma_view(key, 24, |lemma| {
                for previous in &previous_row.nodes {
                    let cost = previous.cost
                        + i64::from(lemma.word_cost)
                        + i64::from(dictionary.connection_cost(previous.right_id, lemma.left_id));
                    target.extend(previous, lemma.surface, cost, lemma.right_id, false);
                }
            });
        }
        let kana = &reading[boundaries[start]..boundaries[start + 1]];
        let target = &mut rows[start + 1];
        for previous in &previous_row.nodes {
            target.extend(
                previous,
                kana,
                previous.cost + i64::from(UNKNOWN_KANA_COST),
                0,
                true,
            );
        }
    }
    let mut finals = std::mem::take(&mut rows[mora_count]).nodes;
    for node in &mut finals {
        node.cost += i64::from(dictionary.connection_cost(node.right_id, 0));
    }
    // 稳定排序取第一条，同分时的先后和句子搜索一致。
    finals.sort_by_key(|node| node.cost);
    finals.into_iter().next().map(|node| BestPath {
        text: node.text,
        cost: node.cost,
        unknown_kana: node.unknown_kana,
        kana: mora_count,
    })
}



#[cfg(test)]
#[path = "matrix/continuing_reference.rs"]
mod continuing_reference;

#[cfg(test)]
mod pruning_tests;

#[cfg(test)]
#[path = "matrix/output_buffer_tests.rs"]
mod output_buffer_tests;

#[cfg(test)]
#[path = "matrix/pending_tests.rs"]
mod pending_tests;

#[cfg(test)]
#[path = "matrix/vector_row_reference.rs"]
mod vector_row_reference;

#[cfg(test)]
#[path = "matrix/inline_row_experiment.rs"]
mod inline_row_experiment;

#[cfg(test)]
#[path = "matrix/inline_row_tests.rs"]
mod inline_row_tests;

#[cfg(test)]
#[path = "matrix/exact_stream_tests.rs"]
mod exact_stream_tests;

#[cfg(test)]
#[path = "matrix/consumed_row_tests.rs"]
mod consumed_row_tests;

#[cfg(test)]
#[path = "matrix/initial_prefix_tests.rs"]
mod initial_prefix_tests;

#[cfg(test)]
#[path = "matrix/row_lifetime_tests.rs"]
mod row_lifetime_tests;

#[cfg(test)]
#[path = "matrix/linear_row_reference.rs"]
mod linear_row_reference;

#[cfg(test)]
#[path = "matrix/rolling_row_tests.rs"]
mod rolling_row_tests;

#[cfg(test)]
#[path = "matrix/full_boundary_reference.rs"]
mod full_boundary_reference;

#[cfg(test)]
#[path = "matrix/boundary_tests.rs"]
mod boundary_tests;


