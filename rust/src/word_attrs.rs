//! 词条领域/语体属性位（v0.9.279）。
//!
//! 离线由 `tools/lexicon/build_word_attrs.py` 生成只读 TSV（`msime-word-attrs.tsv`），
//! 运行时在 init 一次性载入有序数组（二分查找，零额外分配）；只影响同硬分层且权重接近时的
//! 局部次序，不跨桶、不新增候选、不改写首选强命中。

use crate::candidate_ranker::layer_of;

pub const ATTR_COLLOQUIAL: u16 = 1 << 0; // 口语
pub const ATTR_INTERNET: u16 = 1 << 1;   // 网络流行语
pub const ATTR_FORMAL: u16 = 1 << 2;     // 书面/正式
pub const ATTR_PERSON: u16 = 1 << 3;     // 人名
pub const ATTR_PLACE: u16 = 1 << 4;      // 地名
pub const ATTR_ORG: u16 = 1 << 5;        // 机构
pub const ATTR_TECH: u16 = 1 << 6;       // 科技
pub const ATTR_FINANCE: u16 = 1 << 7;    // 金融
pub const ATTR_MEDICAL: u16 = 1 << 8;    // 医疗

pub struct WordAttrs {
    entries: Vec<(Box<str>, u16)>,
}

impl WordAttrs {
    /// 载入按 UTF-8 字节升序排列的 `word\tflags` 只读表；坏行跳过，缺失/空表返回 None。
    pub fn load(path: &std::path::Path) -> Option<Self> {
        let text = std::fs::read_to_string(path).ok()?;
        let mut entries: Vec<(Box<str>, u16)> = Vec::new();
        for line in text.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') { continue; }
            let Some((word, flags)) = line.split_once('\t') else { continue; };
            let Ok(flags) = flags.trim().parse::<u16>() else { continue; };
            if word.is_empty() || flags == 0 { continue; }
            entries.push((word.into(), flags));
        }
        if entries.is_empty() { return None; }
        entries.sort_by(|a, b| a.0.cmp(&b.0));
        entries.dedup_by(|a, b| a.0 == b.0);
        Some(Self { entries })
    }

    pub fn len(&self) -> usize { self.entries.len() }
    pub fn is_empty(&self) -> bool { self.entries.is_empty() }

    pub fn lookup(&self, word: &str) -> u16 {
        self.entries
            .binary_search_by(|(w, _)| w.as_ref().cmp(word))
            .ok()
            .map(|idx| self.entries[idx].1)
            .unwrap_or(0)
    }
}

/// 从上下文末尾文本识别当前领域（科技/金融/医疗），返回属性位掩码。
pub fn context_domains(context: &str) -> u16 {
    const TECH_CUES: &[&str] = &["系统", "软件", "代码", "程序", "电脑", "手机", "网络", "数据", "算法", "模型", "芯片", "接口", "编译", "开发", "服务器", "应用", "人工智能", "大模型"];
    const FIN_CUES: &[&str] = &["股票", "基金", "银行", "投资", "市场", "利率", "汇率", "财报", "证券", "交易", "价格", "经济", "公司", "财报", "涨停"];
    const MED_CUES: &[&str] = &["医院", "医生", "病人", "治疗", "用药", "药物", "症状", "检查", "手术", "健康", "疾病", "门诊", "处方"];
    let mut mask = 0u16;
    for &(bits, cues) in &[
        (ATTR_TECH, TECH_CUES),
        (ATTR_FINANCE, FIN_CUES),
        (ATTR_MEDICAL, MED_CUES),
    ] {
        if cues.iter().any(|cue| context.contains(cue)) {
            mask |= bits;
        }
    }
    mask
}

/// 同硬分层、权重接近（8% 容差）时，把符合当前上下文领域的词提升到同层未匹配词之前。
/// 仅检查前 8 个候选，最多移动一次；无领域上下文/无属性表时不产生任何改动。
pub fn rerank_domain_pref(
    attrs: Option<&WordAttrs>,
    context: &str,
    candidates: &mut Vec<String>,
    sources: &mut Vec<u8>,
    weights: &[i64],
) -> bool {
    let Some(attrs) = attrs else { return false; };
    let domains = context_domains(context);
    if domains == 0 || candidates.len() < 2 || sources.len() != candidates.len() || weights.len() != candidates.len() {
        return false;
    }
    let limit = candidates.len().min(8);
    let leader_layer = layer_of(sources[0]);
    let mut best_pos: Option<(usize, u8)> = None;
    for i in 1..limit {
        let layer = layer_of(sources[i]);
        if layer != leader_layer { continue; }
        if attrs.lookup(candidates[i].as_str()) & domains != 0 {
            best_pos = Some((i, layer));
            break;
        }
    }
    let Some((pos, layer)) = best_pos else { return false; };
    let matched_weight = weights[pos];
    let mut target = None;
    for i in 0..pos {
        if layer_of(sources[i]) != layer { continue; }
        if attrs.lookup(candidates[i].as_str()) & domains != 0 { continue; }
        // 只允许在权重接近（同数量级，差距 ≤8%）时做局部换位，避免领域提示越权压过高频首选。
        if weights[i] <= matched_weight.saturating_mul(108) / 100 && weights[i] >= matched_weight.saturating_mul(92) / 100 {
            target = Some(i);
            break;
        }
    }
    let Some(target) = target else { return false; };
    if target >= pos { return false; }
    let c = candidates.remove(pos);
    candidates.insert(target, c);
    let s = sources.remove(pos);
    sources.insert(target, s);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lookup_and_domain_rerank_respect_layer_and_tolerance() {
        let path = std::env::temp_dir().join(format!("milanime-attrs-{}.tsv", std::process::id()));
        std::fs::write(&path, "# test\n芯片\t64\n模型\t64\n方案\t0\n系统\t64\n").unwrap();
        let attrs = WordAttrs::load(&path).unwrap();
        assert_eq!(attrs.lookup("芯片"), ATTR_TECH);
        assert_eq!(attrs.lookup("不存在"), 0);
        let mut cands = vec!["方案".to_string(), "芯片".to_string(), "其他".to_string()];
        let mut srcs = vec![0u8, 0, 0];
        let weights = vec![1000, 950, 900];
        assert!(rerank_domain_pref(Some(&attrs), "这个系统", &mut cands, &mut srcs, &weights));
        assert_eq!(cands[0], "芯片");
        // 无领域上下文不改动
        let mut cands2 = vec!["方案".to_string(), "芯片".to_string()];
        let mut srcs2 = vec![0u8, 0];
        assert!(!rerank_domain_pref(Some(&attrs), "普通文本", &mut cands2, &mut srcs2, &[1000, 950]));
    }
}
