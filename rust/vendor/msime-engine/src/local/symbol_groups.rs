//! 符号模式（`S`）：按分组码（`xl` 希腊字母、`sx` 数学、`szq` 带圈数字、`jt` 箭头）或符号名（`alpha`、`infinity`）查符号。
//!
//! 两条查法共用一张编进引擎的表，都不读磁盘：
//!
//! - 分组码表是 `symbol_groups.tsv`（`编码<TAB>中文组名<TAB>符号...`）：分组码沿用此前那张表的界面，中文组名和每组的取字规则写在 `scripts/build_symbol_groups.py` 里，组员只按 Unicode 字符数据库 17.0.0 的区块、类别、字符名和分解映射挑选（Unicode License V3，全文在 `resources/licenses/Unicode-License-V3.txt`），组内按码位排序。
//! - LaTeX 命令名读 `latex_symbols.tsv`（本项目自写，MIT；是 msime-dictionary `sources/symbols/latex-symbols.tsv` 的同步副本，与官方短语表「LaTeX 符号」的数据源 `plugins/phrase_table/latex-symbols/symbols.tsv` 逐字节相同，见 `scripts/sync_symbol_tables.py`；放在 crate 里是为了 `cargo package` 能带上它），编进引擎，六个平台不用启用插件也能用：`sum` 得 ∑、`leq` 得 ≤、`pi` 得 π Π、`mathbbr` 得 ℝ。命令名去掉反斜杠和花括号、转成小写，只差大小写的合成一行、小写的在前（`rightarrow` 得 → ⇒），与那个短语表的编码规则相同；`\S`、`\P` 这种只剩一个字母的不收，单个字母是分组码前缀。只在这里查，不进普通打字的混排，`pi`、`in`、`le` 这些短命令名在混排里会和拼音、英文撞上。
//! - 符号名复用混排那半边（`symbol_candidates`）的 `symbol_candidates.tsv`：`alpha` 得 α、`infinity` 得 ∞。
//!
//! 打出的整串是混排表里的拉丁名称（`phi`、`epsilon`）时，正文用的希腊字母（φ、ε）排在最前；接着是整串 LaTeX 命令名的符号（`\phi` 排出来是 ϕ），打出完整命令名就是要那个符号，所以它排在分组之前（`nu` 的 ν 排在以 `nu` 开头的 `num` 组之前）。分组码先认整串（`xl` 只出希腊字母小写），整串没有时按前缀给整组（`x` 出所有以 `x` 开头的组），组内按表的顺序；同一个符号只出一次。符号名在分组码之后给，同样只认整串。都不中时由会话补上原样上屏的兜底行。
//!
//! 行的来源是 `CandidateSource::Emoji`（与 emoji、颜文字、混排符号行同一个值）：选中时整段上屏、结束组字，不学习、不调频、不进个人上下文，也不能置顶、固定或删除。

use crate::types::{CandidateSource, WordItem};

/// 一次最多给出几行符号，分组码与符号名合计。与 Windows 正式版的 `query_symbols` 默认上限 200 一致：一个分组最多几百个符号（`kx` 康熙部首 214 个、`sx` 数学符号 197 个），整组放进列表靠翻页看全；生成器让除康熙部首以外的组都不超过这个数。
pub const SYMBOL_MODE_LIMIT: usize = 200;

const TABLE: &str = include_str!("symbol_groups.tsv");
const LATEX_TABLE: &str = include_str!("latex_symbols.tsv");

/// 表里的一行。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SymbolGroup {
    pub code: &'static str,
    pub name: &'static str,
    /// 空格分隔的符号。
    pub symbols: &'static str,
}

impl SymbolGroup {
    /// 这个组的符号，按表的顺序。
    pub fn symbols(&self) -> impl Iterator<Item = &'static str> {
        self.symbols.split(' ')
    }
}

/// 解析整张表，跳过空行和 `#` 注释；列数不对的行也跳过（表检查会把它们报出来）。
fn parse_groups(text: &'static str) -> Vec<SymbolGroup> {
    text.lines()
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .filter_map(|line| {
            let mut fields = line.split('\t');
            let (Some(code), Some(name), Some(symbols), None) =
                (fields.next(), fields.next(), fields.next(), fields.next())
            else {
                return None;
            };
            Some(SymbolGroup {
                code,
                name,
                symbols,
            })
        })
        .collect()
}

/// 表里的全部组，按文件的先后。
pub fn groups() -> &'static [SymbolGroup] {
    static GROUPS: std::sync::OnceLock<Vec<SymbolGroup>> = std::sync::OnceLock::new();
    GROUPS.get_or_init(|| parse_groups(TABLE))
}

/// LaTeX 命令名表（`\命令名<TAB>U+码位`）按符号模式的编码合并：去掉 `\` 和花括号、转成小写，同一个编码的符号按表的先后，大写开头的那条在表里排在小写的后面。码位解析不了的行跳过，表本身由 `gen_latex_symbols.py --check` 核对。
fn parse_latex(text: &str) -> Vec<(String, Vec<String>)> {
    let mut entries: Vec<(String, Vec<String>)> = Vec::new();
    for line in text.lines() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some((name, point)) = line.split_once('\t') else {
            continue;
        };
        let Some(symbol) = point
            .strip_prefix("U+")
            .and_then(|hex| u32::from_str_radix(hex, 16).ok())
            .and_then(char::from_u32)
        else {
            continue;
        };
        let code: String = name
            .chars()
            .filter(|character| character.is_ascii_alphabetic())
            .map(|character| character.to_ascii_lowercase())
            .collect();
        if code.len() < 2 {
            continue;
        }
        match entries.iter_mut().find(|(known, _)| *known == code) {
            Some((_, symbols)) => symbols.push(symbol.to_string()),
            None => entries.push((code, vec![symbol.to_string()])),
        }
    }
    entries
}

/// LaTeX 命令名（符号模式的编码）→ 符号。
fn latex_names() -> &'static std::collections::HashMap<String, Vec<String>> {
    static NAMES: std::sync::OnceLock<std::collections::HashMap<String, Vec<String>>> =
        std::sync::OnceLock::new();
    NAMES.get_or_init(|| parse_latex(LATEX_TABLE).into_iter().collect())
}

/// 编码只认 ASCII 字母，统一转小写；含别的字符时返回空串（查不到任何符号）。
fn normalize(code: &str) -> String {
    if code.is_empty() || !code.bytes().all(|byte| byte.is_ascii_alphabetic()) {
        return String::new();
    }
    code.to_ascii_lowercase()
}

/// 符号模式的行：先按整串拉丁名称和 LaTeX 命令名出，再按整串分组码出、未命中时按分组码前缀出，最后按其余符号名（中文名称的全拼、首字母）整串出。`code` 是去掉入口字母之后的输入。
pub fn query_symbol_mode(code: &str, limit: usize) -> Vec<WordItem> {
    let code = normalize(code);
    if code.is_empty() || limit == 0 {
        return Vec::new();
    }
    let mut rows: Vec<WordItem> = Vec::new();
    let mut push = |symbol: &str| {
        if rows.len() == limit || rows.iter().any(|row| row.word == symbol) {
            return;
        }
        rows.push(WordItem::new(
            code.clone(),
            symbol,
            0,
            CandidateSource::Emoji,
            "",
        ));
    };
    for symbol in crate::local::symbol_candidates::latin_name_symbols(&code) {
        push(symbol);
    }
    for symbol in latex_names().get(code.as_str()).into_iter().flatten() {
        push(symbol);
    }
    let groups = groups();
    // 有整串分组码时只返回该组，输入尚未完整时才按前缀列出相关组。
    let exact = groups.iter().any(|group| group.code == code);
    for group in groups {
        if (exact && group.code == code) || (!exact && group.code.starts_with(&code)) {
            for symbol in group.symbols() {
                push(symbol);
            }
        }
    }
    // 符号名：`alpha`、`infinity`、`gamma` 这些名称本身就是字母，与分组码共用同一段输入。
    for row in crate::local::symbol_candidates::query_mixed_symbols(
        &code,
        crate::types::SchemeType::Quanpin,
        crate::shuangpin::profile::default_profile(),
    ) {
        push(&row.item.word);
    }
    rows
}


