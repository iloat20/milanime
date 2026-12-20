//! 主机基准热路径分段计时（thread_local Cell，单次按键路径上只有少量 `Instant::now` 开销）。
//!
//! 这些指标只供主机基准/诊断读取，不随 JNI 暴露。各阶段按作用域累加（同一键内多次进入累加），
//! 父阶段天然包含子阶段，报告中按嵌套关系解读；不参与候选排序或学习语义。

use std::cell::Cell;
use std::time::Instant;

/// 整次 `Session::character`（含方案追加与候选刷新）。
pub const SESSION_CHAR: usize = 0;
/// `refresh_candidates` 整段（请求构建 + 词典查询 + 晶格解码）。
pub const REFRESH: usize = 1;
/// 全拼词典 `QuanpinDictionary::query` 整段（精确 + 模糊合并）。
pub const DICT: usize = 2;
/// 模糊音候选展开与合并。
pub const FUZZY: usize = 3;
/// 整句晶格解码（Viterbi / n-gram / 个人模型打分）。
pub const DECODE: usize = 4;
/// SQLite 词条行读取（单路径词典页查询）。
pub const SQL: usize = 5;
/// 方案按键追加（raw 输入拼接，不含候选刷新）。
pub const SCHEME: usize = 6;
/// 刷新后的混排管线（`update_mixed_candidates`：个人重排/英文/快捷短语/多语/固定位置）。
pub const MIXED: usize = 7;
/// 混排管线下的快捷短语（个人词库日志）查询。
pub const QUICK: usize = 8;
/// 混排管线下的英文前缀候选查询。
pub const ENGLISH: usize = 9;
/// 混排管线下的个人上下文重排打分。
pub const PERSONAL: usize = 10;
pub const STAGE_COUNT: usize = 11;

thread_local! {
    static STAGE: [Cell<u64>; STAGE_COUNT] = [const { Cell::new(0) }; STAGE_COUNT];
}

/// 把一段耗时（微秒）累加到指定阶段。
pub fn add(idx: usize, us: u64) {
    if idx < STAGE_COUNT {
        STAGE.with(|s| s[idx].set(s[idx].get() + us));
    }
}

/// 读取指定阶段当前累计值（微秒）。
pub fn stage(idx: usize) -> u64 {
    STAGE.with(|s| s[idx].get())
}

/// 读取全部阶段累计值（微秒），顺序见本模块常量。
pub fn stages() -> [u64; STAGE_COUNT] {
    STAGE.with(|s| {
        [
            s[0].get(),
            s[1].get(),
            s[2].get(),
            s[3].get(),
            s[4].get(),
            s[5].get(),
            s[6].get(),
            s[7].get(),
            s[8].get(),
            s[9].get(),
            s[10].get(),
        ]
    })
}

/// 清零全部阶段计数（每轮基准前后调用）。
pub fn reset() {
    STAGE.with(|s| {
        for cell in s.iter() {
            cell.set(0);
        }
    });
}

/// 作用域计时器：构造记录起点，drop 时把本段耗时累加到指定阶段。
pub struct Scope {
    idx: usize,
    start: Instant,
}

impl Scope {
    pub fn new(idx: usize) -> Self {
        Self {
            idx,
            start: Instant::now(),
        }
    }
}

impl Drop for Scope {
    fn drop(&mut self) {
        add(self.idx, self.start.elapsed().as_micros() as u64);
    }
}

/// 诊断环境开关只读一次，避免生产热路径每键查询进程环境变量。
pub fn profile_mixed() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| std::env::var_os("MILANIEM_PROFILE_MIXED").is_some())
}
pub fn profile_refresh() -> bool {
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| std::env::var_os("MILANIEM_PROFILE_REFRESH").is_some())
}
