//! The syllable graph and its complete segmentations (quanpin.md §4.1), used for alternative segmentations of short inputs and by `normalize_full_pinyin`.

use super::syllables::{intact_piece, MAX_SYLLABLE_LENGTH};

pub const SYLLABLE_GRAPH_PATH_LIMIT: usize = 32;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SyllableEdge {
    pub end: usize,
    pub syllable: &'static str,
}

/// `edges[start]` lists the intact syllables starting at `start`, longest first, pruned to those from which the end is reachable. Empty input or input containing `'` has no edges.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct SyllableGraph {
    pub input_length: usize,
    pub edges: Vec<Vec<SyllableEdge>>,
}

/// QU:245-285.
pub fn build_syllable_graph(pinyin: &str) -> SyllableGraph {
    let bytes = pinyin.as_bytes();
    let length = bytes.len();
    let mut graph = SyllableGraph {
        input_length: length,
        edges: vec![Vec::new(); length + 1],
    };
    if pinyin.is_empty() || pinyin.contains('\'') {
        return graph;
    }
    for start in 0..length {
        let bucket_capacity = MAX_SYLLABLE_LENGTH.min(length - start);
        for end in (start + 1..=length.min(start + MAX_SYLLABLE_LENGTH)).rev() {
            if let Some(syllable) = intact_piece(&bytes[start..end]) {
                let edges = &mut graph.edges[start];
                if edges.capacity() == 0 {
                    edges.reserve(bucket_capacity);
                }
                edges.push(SyllableEdge { end, syllable });
            }
        }
    }
    let mut reaches_end = vec![false; length + 1];
    reaches_end[length] = true;
    for start in (0..length).rev() {
        let edges = &mut graph.edges[start];
        edges.retain(|edge| reaches_end[edge.end]);
        reaches_end[start] = !edges.is_empty();
    }
    graph
}

/// Depth-first from 0 in edge order, stopping at `path_limit` paths (QU:288-325).
pub fn enumerate_complete_segmentations(
    graph: &SyllableGraph,
    path_limit: usize,
) -> Vec<Vec<String>> {
    fn visit(
        graph: &SyllableGraph,
        position: usize,
        path_limit: usize,
        current: &mut Vec<&'static str>,
        result: &mut Vec<Vec<String>>,
    ) {
        if result.len() >= path_limit {
            return;
        }
        if position == graph.input_length {
            if result.is_empty() {
                result.reserve_exact(path_limit);
            }
            result.push(
                current
                    .iter()
                    .map(|syllable| (*syllable).to_owned())
                    .collect(),
            );
            return;
        }
        for edge in &graph.edges[position] {
            if current.capacity() == 0 {
                current.reserve_exact(graph.input_length);
            }
            current.push(edge.syllable);
            visit(graph, edge.end, path_limit, current, result);
            current.pop();
            if result.len() >= path_limit {
                return;
            }
        }
    }

    let mut result = Vec::new();
    if path_limit == 0 || graph.input_length == 0 || graph.edges.len() != graph.input_length + 1 {
        return result;
    }
    visit(graph, 0, path_limit, &mut Vec::new(), &mut result);
    result
}


