//! Injectable clocks. The personal-learning windows (3 s context keep, 8 s chain pause, 10 s pick-pair gap) read the steady clock and the date/time mode reads the local wall clock; tests replace both.

use std::sync::Arc;

use crate::time::Instant;

use crate::local::date_time::LocalDateTime;

/// 本地墙钟。九宫格会话也读它（组字里的日期时间行），所以和输入会话共用一份。
pub type LocalClock = Arc<dyn Fn() -> LocalDateTime + Send + Sync>;

pub struct Clock {
    pub steady: Box<dyn Fn() -> Instant + Send>,
    pub local: LocalClock,
}

impl Default for Clock {
    fn default() -> Self {
        Self {
            steady: Box::new(Instant::now),
            local: Arc::new(default_local),
        }
    }
}

#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
fn default_local() -> LocalDateTime {
    crate::local::date_time::current_local_date_time()
}

/// wasm 上 `OffsetDateTime::now_local` 会 panic，所以按 UTC 读宿主注入的 Unix 毫秒；没有注入时是 Unix 纪元。网页宿主关闭了本地模式，这里只是保护。
#[cfg(all(target_family = "wasm", target_os = "unknown"))]
fn default_local() -> LocalDateTime {
    utc_local_date_time(crate::time::host_wall_ms().unwrap_or(0.0))
}

#[cfg(any(test, all(target_family = "wasm", target_os = "unknown")))]
fn utc_local_date_time(unix_ms: f64) -> LocalDateTime {
    let nanos = if unix_ms.is_finite() {
        // 越界的读数由 from_unix_timestamp_nanos 拒绝，落回纪元
        (unix_ms * 1_000_000.0) as i128
    } else {
        0
    };
    let now = ::time::OffsetDateTime::from_unix_timestamp_nanos(nanos)
        .unwrap_or(::time::OffsetDateTime::UNIX_EPOCH);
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


