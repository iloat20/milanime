//! 首选切分之外的完整词条；不展开备选切分的短词或组句。

use super::*;

/// 覆盖全部已输入字节仍可能只是末音节补全；必须连实际读音也完全吻合。
pub(super) fn covers_complete_input(row: &CantoneseCandidate, input: &str) -> bool {
    row.end == input.trim_end_matches('\'').len()
        && row
            .key
            .bytes()
            .filter(|&byte| byte != b' ')
            .eq(input.bytes().filter(|&byte| byte != b'\''))
}

#[derive(Default)]
pub(super) struct Alternatives {
    input: String,
    paths: Vec<Segmentation>,
    inventory: Option<Arc<Inventory>>,
    key: String,
    entries: Vec<LanguageEntry>,
}

impl Alternatives {
    pub(super) fn append(
        &mut self,
        input: &str,
        inventory: &Arc<Inventory>,
        dictionary: CantoneseLexicon<'_>,
        candidates: &mut Vec<CantoneseCandidate>,
    ) -> Result<()> {
        if self.input != input
            || self
                .inventory
                .as_ref()
                .is_none_or(|cached| !Arc::ptr_eq(cached, inventory))
        {
            self.inventory = Some(inventory.clone());
            self.input.clear();
            self.input.push_str(input);
            // 保留分段器原有的 16 条路径上限；重复查询只复用路径，词条仍读当前用户词库。
            self.paths = syllable::segment(input, inventory);
        }
        let end = input.trim_end_matches('\'').len();
        let mut insertion = candidates
            .iter()
            .position(|row| row.end < end)
            .unwrap_or(candidates.len());
        for reading in self.paths.iter().skip(1) {
            if reading.ends_in_prefix() || reading.end() != end {
                continue;
            }
            reading.key_into(input, reading.syllables.len(), &mut self.key);
            dictionary.lookup_into(&self.key, SPAN_LIMIT, &mut self.entries)?;
            for entry in &self.entries {
                if candidates
                    .iter()
                    .any(|row| row.end == end && row.text == entry.text)
                {
                    continue;
                }
                candidates.insert(
                    insertion,
                    CantoneseCandidate {
                        text: entry.text.clone(),
                        key: self.key.clone(),
                        weight: entry.weight,
                        syllables: reading.syllables.len(),
                        end,
                        composed: false,
                    },
                );
                insertion += 1;
            }
        }
        Ok(())
    }
}


