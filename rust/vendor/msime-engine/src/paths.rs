//! The four runtime roots a session reads and writes. Paths are captured at construction, so changing the process environment cannot redirect a live session. The working dictionaries under `dictionaries` are durable user data, never a disposable cache.
//!
//! `prepare_runtime_paths`, which stages a generation directory, lives in `user_dictionary::generation` because it replays the journal.

use std::fs::{File, OpenOptions};
use std::io;
use std::path::{Component, Path, PathBuf};

use crate::assets;
use crate::diagnostics;
use crate::error::{EngineError, Result};

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RuntimePaths {
    /// The immutable packaged bundle.
    pub resources: PathBuf,
    /// The journal, learned glosses and hand-written translations.
    pub user_data: PathBuf,
    pub cache: PathBuf,
    /// The generation directory holding the mutable working copies (`user_data/dictionaries/<content id>`).
    pub dictionaries: PathBuf,
}

impl RuntimePaths {
    /// 资源包里的文件。名字是 `assets` 里的常量，或已被 `helpcode::custom_schema_stem` 化成单个普通路径成分的自定义辅助码名。现名文件缺席、`assets::LEGACY_NAMES` 里的旧名文件在场时返回旧名路径。
    pub fn resource(&self, name: &str) -> PathBuf {
        join_current_or_legacy(&self.resources, name)
    }

    pub fn user(&self, name: &str) -> PathBuf {
        join(&self.user_data, name)
    }

    /// 与 `resource` 一样，现名缺席而旧名文件在场时返回旧名。
    pub fn dictionary(&self, name: &str) -> PathBuf {
        join_current_or_legacy(&self.dictionaries, name)
    }

    /// Every root must be absolute; a relative root would resolve against whatever the host's working directory happens to be.
    pub fn validate(&self) -> Result<()> {
        for root in [
            &self.resources,
            &self.user_data,
            &self.cache,
            &self.dictionaries,
        ] {
            // wasm32-unknown-unknown 上 std 的 `is_absolute` 恒为 false（它还要求路径前缀），所以那里以有根路径为绝对路径。
            #[cfg(all(target_family = "wasm", target_os = "unknown"))]
            let absolute = root.has_root();
            #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
            let absolute = root.is_absolute();
            if !absolute {
                return Err(EngineError::invalid(
                    diagnostics::RUNTIME_DIRECTORIES_MUST_BE_ABSOLUTE,
                ));
            }
        }
        Ok(())
    }
}

/// An empty root, an empty name or an absolute name yields an empty path, which every reader treats as a missing file, as the C++ did.
fn join(root: &Path, name: &str) -> PathBuf {
    if root.as_os_str().is_empty() || name.is_empty() || Path::new(name).is_absolute() {
        return PathBuf::new();
    }
    root.join(name)
}

/// `join`，但现名不存在而 `assets::LEGACY_NAMES` 中对应的旧名存在时返回旧名路径。两者都不存在时返回现名，读者报告的仍是缺少现名文件。
fn join_current_or_legacy(root: &Path, name: &str) -> PathBuf {
    let current = join(root, name);
    if current.as_os_str().is_empty() || std::fs::symlink_metadata(&current).is_ok() {
        return current;
    }
    assets::LEGACY_NAMES
        .iter()
        .find(|(present, _)| *present == name)
        .map(|(_, legacy)| root.join(legacy))
        .filter(|legacy| std::fs::symlink_metadata(legacy).is_ok())
        .unwrap_or(current)
}

/// 存储路径可以经过的系统链接只在 `msime-path-trust` 里列一次。
pub(crate) use msime_path_trust::is_trusted_system_alias;

/// Open an Engine asset without following a leaf symlink. Callers still
/// validate the file format and size through their own loaders; this closes
/// the check-then-open race between those checks and the read or mapping.
///
/// 只读打开，所以多链接文件在所在目录只有 root 或当前用户能写时也放行（`msime_path_trust::multi_link_is_trusted`）：Nix 的 store 去重、ostree 部署会把安装目录里的资源合并成硬链接（#6386）。
pub(crate) fn open_file_no_follow(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        // A replaced asset may be a FIFO; opening it on the engine thread must not block.
        options.custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
        options.custom_flags(FILE_FLAG_OPEN_REPARSE_POINT);
    }
    let file = options.open(path)?;
    let metadata = file.metadata()?;
    if !metadata.is_file()
        || !(has_single_link(&file)? || msime_path_trust::multi_link_is_trusted(&file, path)?)
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "engine asset is not a regular file with a trusted link count",
        ));
    }
    Ok(file)
}

/// 已打开的文件是否只有一个硬链接。engine 里拒绝硬链接的地方都用这一份：Windows 上标准库的 `MetadataExt::number_of_links` 还是不稳定特性（`windows_by_handle`），各处自己写就会在 Windows 上编译失败；这里经 `winapi-util` 读硬链接数，与 `msime_client_core::file_lock::has_single_link` 相同（engine 不依赖 client-core，用不了那一份）。
#[cfg(unix)]
pub(crate) fn has_single_link(file: &File) -> io::Result<bool> {
    use std::os::unix::fs::MetadataExt;
    Ok(file.metadata()?.nlink() == 1)
}

/// 已打开的文件是否只有一个硬链接；见 Unix 版的说明。
#[cfg(windows)]
pub(crate) fn has_single_link(file: &File) -> io::Result<bool> {
    Ok(winapi_util::file::information(file)?.number_of_links() == 1)
}

/// 没有硬链接计数可读的平台一律按单链接处理。
#[cfg(not(any(unix, windows)))]
pub(crate) fn has_single_link(_: &File) -> io::Result<bool> {
    Ok(true)
}

/// 路径上的数据库文件是否只有一个硬链接。Unix 直接读 `metadata` 的 `nlink`；Windows 的硬链接数只能经句柄读，所以先不跟随重解析点地打开它。
#[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
fn path_has_single_link(path: &Path, metadata: &std::fs::Metadata) -> io::Result<bool> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let _ = path;
        Ok(metadata.nlink() == 1)
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
        let _ = metadata;
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
            .open(path)?;
        has_single_link(&file)
    }
    #[cfg(not(any(unix, windows)))]
    {
        let _ = (path, metadata);
        Ok(true)
    }
}

/// SQLite's `SQLITE_OPEN_NOFOLLOW` rejects trusted system aliases such as
/// macOS `/var` when they remain in the path. Reject untrusted components first,
/// then canonicalize only the parent so the SQLite flag protects the leaf while
/// normal platform storage roots continue to work.
pub(crate) fn sqlite_path_no_follow(path: &Path) -> io::Result<PathBuf> {
    sqlite_path_no_follow_with_parent_policy(path, true, false)
}

/// [`sqlite_path_no_follow`] for a database opened with `SQLITE_OPEN_READ_ONLY`. A read never changes the other end of a hard link, so a multi-link file is accepted where its directory only root or the current user can write (`msime_path_trust::multi_link_path_is_trusted`): Nix store dedup and ostree deployments hard-link bundled dictionaries (#6386). A database that is written keeps requiring a single link.
pub(crate) fn sqlite_read_only_path_no_follow(path: &Path) -> io::Result<PathBuf> {
    sqlite_path_no_follow_with_parent_policy(path, true, true)
}

/// Resolve a database's parent directory while protecting only the final path
/// component with SQLite's `SQLITE_OPEN_NOFOLLOW` flag. This is used by
/// packaged language dictionaries, whose established contract permits an
/// application supplied directory alias. They are opened read-only, so the
/// link count follows [`sqlite_read_only_path_no_follow`].
pub(crate) fn sqlite_path_no_follow_allow_parent_symlinks(path: &Path) -> io::Result<PathBuf> {
    sqlite_path_no_follow_with_parent_policy(path, false, true)
}

fn sqlite_path_no_follow_with_parent_policy(
    path: &Path,
    reject_parent_symlinks: bool,
    read_only: bool,
) -> io::Result<PathBuf> {
    #[cfg(all(target_family = "wasm", target_os = "unknown"))]
    {
        let _ = (reject_parent_symlinks, read_only);
        Ok(path.to_owned())
    }
    #[cfg(not(all(target_family = "wasm", target_os = "unknown")))]
    {
        if reject_parent_symlinks {
            msime_path_trust::reject_symlinked_components(path)?;
        }
        let parent = path.parent().ok_or_else(|| {
            io::Error::new(io::ErrorKind::InvalidInput, "database path has no parent")
        })?;
        let name = path.file_name().ok_or_else(|| {
            io::Error::new(io::ErrorKind::InvalidInput, "database path has no filename")
        })?;
        let resolved = std::fs::canonicalize(parent)?.join(name);
        if let Ok(metadata) = std::fs::symlink_metadata(&resolved) {
            if metadata.file_type().is_symlink()
                || !(path_has_single_link(&resolved, &metadata)?
                    || read_only && msime_path_trust::multi_link_path_is_trusted(&resolved)?)
            {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "database is not a regular file with a trusted link count",
                ));
            }
        }
        Ok(resolved)
    }
}

/// `join` for a name that came from outside the crate: a `..` component is refused rather than allowed to escape the root (`runtime_paths.cpp:14-23`).
#[cfg_attr(
    not(test),
    expect(
        dead_code,
        reason = "no caller joins a user-derived name: the custom helpcode schema is guarded by custom_schema_stem, which refuses separators and a leading dot, matching helpcode_utils.cpp:37-40"
    )
)]
pub fn join_checked(root: &Path, name: &str) -> Result<PathBuf> {
    if Path::new(name)
        .components()
        .any(|part| matches!(part, Component::ParentDir))
    {
        return Err(EngineError::invalid(
            diagnostics::RUNTIME_ASSET_PATH_ESCAPES,
        ));
    }
    Ok(join(root, name))
}


// ---------------------------------------------------------------------------
// v0.9.265（P1-3）：Android APK 内未压缩资产的直接 mmap。
//
// APK 里的只读大文件（.qj/.bin/.gram/.safetensors）不再首次启动时整份解压到
// filesDir/dict：宿主把 AssetManager.openFd 得到的 (APK 路径, offset, length)
// 写进 `<dict_dir>/apk_assets.tsv`，这里按文件名登记。资源/代次目录里同名文件
// 缺席时，读者直接 mmap APK 文件的对应切片；文件在场（桌面、单测、旧安装）
// 时仍按原路径映射，不改变任何桌面/测试语义。
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
struct ApkAssetBacking {
    apk: PathBuf,
    offset: u64,
    len: u64,
}

static APK_ASSETS: std::sync::RwLock<Option<std::collections::HashMap<String, ApkAssetBacking>>> =
    std::sync::RwLock::new(None);

/// 读取宿主写入的 `<dict_dir>/apk_assets.tsv`（`name\tapk\toffset\tlength`）。
/// v0.9.266：改为可重复登记（带替换语义），支持测试/运行时切换词库目录/未来热更新，
/// 不再被进程内第一个目录永久钉死；损坏或缺失的文件登记为空表，读者退回普通文件路径。
pub fn register_apk_asset_map(manifest: &Path) {
    let mut table = std::collections::HashMap::new();
    let metadata = std::fs::symlink_metadata(manifest).ok();
    let readable = metadata.as_ref().is_some_and(|m| m.file_type().is_file() && m.len() <= 64 * 1024);
    if readable {
        if let Ok(text) = std::fs::read_to_string(manifest) {
            for line in text.lines() {
                let fields: Vec<&str> = line.split('\t').collect();
                if fields.len() != 4 {
                    continue;
                }
                let (name, apk, offset, len) = (fields[0], fields[1], fields[2], fields[3]);
                let (Ok(offset), Ok(len)) = (offset.parse::<u64>(), len.parse::<u64>()) else {
                    continue;
                };
                if name.is_empty()
                    || name.contains('/')
                    || name.contains('\\')
                    || name == "."
                    || name == ".."
                    || len == 0
                    || apk.is_empty()
                {
                    continue;
                }
                let apk = PathBuf::from(apk);
                if !apk.is_absolute() {
                    continue;
                }
                let Ok(apk_meta) = std::fs::symlink_metadata(&apk) else {
                    continue;
                };
                if !apk_meta.file_type().is_file()
                    || offset.checked_add(len).is_none_or(|end| end > apk_meta.len())
                {
                    continue;
                }
                table.insert(name.to_owned(), ApkAssetBacking { apk, offset, len });
            }
        }
    }
    if let Ok(mut slot) = APK_ASSETS.write() {
        *slot = Some(table);
    }
}

/// 该资源名是否由 APK 资产直接映射提供（不需要在代次目录里复制副本）。
pub fn apk_asset_backed(name: &str) -> bool {
    APK_ASSETS
        .read()
        .ok()
        .and_then(|slot| slot.as_ref().map(|table| table.contains_key(name)))
        .unwrap_or(false)
}

/// 只读映射：路径上有普通文件时映射整文件（沿用 `open_file_no_follow`，拒绝符号链接、
/// 目录与硬链接数据库）；路径缺席但文件名登记为 APK 资产时映射 APK 切片。返回 `None`
/// 表示既没有文件也不是登记资产，调用方按原语义回退/降级。
#[allow(unsafe_code)]
pub fn map_asset_or_file(path: &Path) -> Option<memmap2::Mmap> {
    if std::fs::symlink_metadata(path).is_ok() {
        let file = open_file_no_follow(path).ok()?;
        let metadata = file.metadata().ok()?;
        if !metadata.is_file() || metadata.len() == 0 {
            return None;
        }
        // SAFETY: 文件以只读句柄打开且不跟随符号链接；调用方（词库/模型 mmap 后端）要求
        // 文件在映射存活期间不被就地改写，映射由返回的 Mmap 持有。
        return unsafe { memmap2::MmapOptions::new().map(&file).ok() };
    }
    let name = path.file_name()?.to_str()?;
    let asset = {
        let slot = APK_ASSETS.read().ok()?;
        slot.as_ref()?.get(name)?.clone()
    };
    let file = File::open(&asset.apk).ok()?;
    let metadata = file.metadata().ok()?;
    if !metadata.is_file()
        || asset.len == 0
        || asset.offset.checked_add(asset.len).is_none_or(|end| end > metadata.len())
    {
        return None;
    }
    // SAFETY: APK 以只读句柄打开，切片边界已按文件长度校验；APK 在进程生命周期内只读，
    // 且映射随返回的 Mmap 存活，不会读到被截断/改写的内容。
    unsafe {
        memmap2::MmapOptions::new()
            .offset(asset.offset)
            .len(asset.len as usize)
            .map(&file)
            .ok()
    }
}

/// 需要拥有字节的读者（例如 CLM1 上下文模型）用的有界读取：先尝试映射再复制，APK 资产
/// 与普通文件走同一条路径。
pub fn read_asset_or_file(path: &Path, max_len: u64) -> Option<Vec<u8>> {
    let map = map_asset_or_file(path)?;
    if map.len() as u64 > max_len {
        return None;
    }
    Some(map.to_vec())
}


