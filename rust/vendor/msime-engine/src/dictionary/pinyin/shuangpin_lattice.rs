//! 双拼词网格的混合声母跨度查询，完整音节仍然精确匹配。

use super::*;

impl PinyinDatabase {
    pub(crate) fn query_lattice_span_with_mixed_initials(
        &self,
        span: &[String],
        limit: usize,
    ) -> Vec<DictRow> {
        if span.iter().all(|part| is_intact(part))
            || span
                .split_last()
                .is_some_and(|(_, leading)| leading.iter().all(|part| is_intact(part)))
        {
            return self.query_lattice_span_with_trailing_initial(span, limit);
        }
        if self.connection.is_none()
            || span.is_empty()
            || limit == 0
            || !span.iter().all(|part| {
                is_intact(part) || (is_prefix(part) && extract_initial_token(part) == part)
            })
        {
            return Vec::new();
        }
        let Some(table) = build_table_name(span) else {
            return Vec::new();
        };
        let jp = segments_to_jianpin(span);
        let scan_limit = sql_limit(build_mixed_jianpin_scan_limit(limit));
        let mut result = Vec::new();
        self.visit_rows_until(&jianpin_sql(&table, scan_limit), [jp.as_str()], |row| {
            let mut actual = row.key.split('\'');
            let matches = span.iter().all(|expected| {
                let Some(syllable) = actual.next() else {
                    return false;
                };
                is_intact(syllable)
                    && if is_intact(expected) {
                        syllable == canonical_lattice_syllable(expected)
                    } else {
                        extract_initial_token(syllable) == expected
                    }
            }) && actual.next().is_none();
            if matches {
                result.push(row);
            }
            result.len() < limit
        });
        result
    }
}


