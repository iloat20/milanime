//! 代次准备（core-session.md §12、data-formats.md §3、`runtime_paths.cpp:116-182`）：`user_data/dictionaries/<content id>` 里是经 backup API 复制的 `msime-pinyin.db` 与 `msime-english.db`（资源单独发布的 `msime-wubi.db` 五笔码表并回前者），回放过用户日志，旁边还有 n-gram 表。不读 `msime-pinyin.db` 的方案集合（见 `SchemeSet::reads_main_dictionary`）准备的代次没有它；不要求 `msime-english.db` 的集合（见 `SchemeSet::requires_english_dictionary`）在资源目录没带它时，代次里也没有它。

use std::fs::{self, OpenOptions};
use std::io::{self, ErrorKind, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, SystemTime};

use rusqlite::backup::{Backup, StepResult};
use rusqlite::{Connection, OpenFlags};

use crate::assets;
use crate::diagnostics;
use crate::error::{EngineError, Result};
use crate::paths::RuntimePaths;
use crate::types::SchemeSet;
use crate::user_dictionary::journal::{open_database, quarantine_corrupt_journal};
use crate::user_dictionary::replay::{replay, replay_english, replay_without_english};
use crate::user_dictionary::reset::restore_interrupted_reset;
use crate::wubi::provider::ensure_reverse_indexes;

pub const MAX_CONTENT_ID_LENGTH: usize = 128;

/// Tables the lattice reads through `RuntimePaths::dictionary`. They are built from one generation's vocabulary, so they live beside it, and a resource set without them simply leaves the decoder without them (RP:56-59).
const GENERATION_COPIES: [&str; 5] = [
    assets::BIGRAM_TABLE,
    assets::TRIGRAM_TABLE,
    assets::PINYIN_QJ,
    assets::PINYIN_INDEX,
    assets::NEXT_WORD_INDEX,
];

/// 暂存目录名的后缀，见 [`prepare_runtime_paths_for`]。
const STAGE_SUFFIX: &str = ".incoming";

/// 清理时先把被丢下的暂存目录改名成这个后缀认领，再删。
const CLAIMED_STAGE_SUFFIX: &str = ".removing";

/// 暂存目录多久没有任何写入才算被丢下。真在准备的进程一直在写：复制约 200 MB 的词库、回放日志、建索引，最慢的设备上两次写入之间也只隔几十秒，一次完整准备在几分钟以内；一小时留出几十倍余量。代价是被杀留下的半截目录要等下一次在一小时后的准备才被删，期间只占空间，不再挡住准备。
const ABANDONED_STAGE_AGE: Duration = Duration::from_secs(60 * 60);

/// `msime-wubi.db` 里单独发布、准备代次时并回工作主词库的五笔码表。逐表并入：旧的发布没有 `wubixsj`，之后下载的码表带着它时只补这一张。
const SPLIT_WUBI_TABLES: [&str; 3] = ["wubi86", "wubi98", "wubixsj"];

/// 建会话时把下载的码表并进代次（[`merge_downloaded_wubi`]）后、回放日志完成前，工作主词库里留着的标记表。与并进来的表在同一个事务里建，回放成功后删掉：回放失败（例如另一个进程占着写锁）时表已经在了，下一次建会话看到它就再回放一遍，不会因为表都在了就再也不回放。
const WUBI_REPLAY_PENDING: &str = "msime_wubi_replay_pending";

/// 校验代次 id（1 到 128 个 `[0-9A-Za-z_-]`）和三个互不重叠的绝对路径根，建好 `user_data` 和 `cache`，清掉被丢下的暂存目录，然后要么对已就绪的代次重新回放日志（补上它缺的 n-gram 表），要么在这次尝试独有的 `<id>.<随机串>.incoming` 里暂存、回放、写 `.ready` 再改名就位。暂存失败只删自己的目录；同一个代次被别的进程抢先发布时用那一份。
pub fn prepare_runtime_paths(
    resources: &Path,
    user_data: &Path,
    cache: &Path,
    content_id: &str,
) -> Result<RuntimePaths> {
    prepare_runtime_paths_for(resources, user_data, cache, content_id, SchemeSet::ALL)
}

/// 与 [`prepare_runtime_paths`] 相同，但 `msime-english.db` 视为可选：资源目录带了才复制进代次，
/// 没带时不要求、不复制，回放日志时跳过英文行（项目已移除英文输入，不再随包附带该库）。
pub fn prepare_runtime_paths_without_english(
    resources: &Path,
    user_data: &Path,
    cache: &Path,
    content_id: &str,
) -> Result<RuntimePaths> {
    prepare_runtime_paths_impl(resources, user_data, cache, content_id, SchemeSet::ALL, false)
}

/// 按会话允许的方案准备代次，资源目录只要有这些方案读的词库。`schemes` 读 `msime-pinyin.db`（[`SchemeSet::reads_main_dictionary`]，即含全拼、双拼或五笔）时与 [`prepare_runtime_paths`] 完全相同：`msime-pinyin.db` 和 `msime-english.db` 都必须在资源目录里，都复制进代次。不读它时（只有日文、韩语、越南语、藏文、粤语、注音、笔画这类方案）资源目录不必有它，代次里也没有它；这样的集合也不要求 `msime-english.db`（[`SchemeSet::requires_english_dictionary`]），资源目录带了它就复制进代次、日志只回放英文行（`replay_english`），没带就连它也没有、日志一行也不回放（记录留在日志里，以后带英文库的代次照样回放）。粤语、注音、笔画的语言库和日文模型不经过代次，会话从 `SessionOptions` 给的路径或资源目录直接读。
pub fn prepare_runtime_paths_for(
    resources: &Path,
    user_data: &Path,
    cache: &Path,
    content_id: &str,
    schemes: SchemeSet,
) -> Result<RuntimePaths> {
    prepare_runtime_paths_impl(resources, user_data, cache, content_id, schemes, true)
}

fn prepare_runtime_paths_impl(
    resources: &Path,
    user_data: &Path,
    cache: &Path,
    content_id: &str,
    schemes: SchemeSet,
    require_english: bool,
) -> Result<RuntimePaths> {
    let main_dictionary = schemes.reads_main_dictionary();
    let english_required = require_english && (main_dictionary || schemes.requires_english_dictionary());
    if !valid_content_id(content_id) {
        return Err(EngineError::invalid(
            diagnostics::INVALID_RUNTIME_CONTENT_ID,
        ));
    }
    let result = RuntimePaths {
        resources: resources.to_owned(),
        user_data: user_data.to_owned(),
        cache: cache.to_owned(),
        dictionaries: user_data.join("dictionaries").join(content_id),
    };
    result.validate()?;
    // Each root has a different lifetime, so validate before creating anything: clearing the cache must not delete durable data, and preparation must not write inside immutable resources (RP:126-128).
    let resource_root = weakly_canonical(resources)?;
    let user_root = weakly_canonical(user_data)?;
    let cache_root = weakly_canonical(cache)?;
    if roots_overlap(&resource_root, &user_root)
        || roots_overlap(&resource_root, &cache_root)
        || roots_overlap(&user_root, &cache_root)
    {
        return Err(EngineError::invalid(diagnostics::RUNTIME_ROOTS_OVERLAP));
    }
    reject_redirected_directory(user_data)?;
    reject_redirected_directory(cache)?;
    fs::create_dir_all(user_data)?;
    fs::create_dir_all(cache)?;
    reject_redirected_directory(user_data)?;
    reject_redirected_directory(cache)?;
    // 重置途中被杀时日志可能还挪在备份里，先放回来，否则下面会当作没有日志、从空日志开始。
    restore_interrupted_reset(&result.user(assets::USER_JOURNAL));
    // 不是数据库的日志会在下面的回放中每次启动都失败，让宿主永远无法启动；先把它挪开，从空日志开始。宿主 API 会在进入这里之前上报挪动结果；这里覆盖其余调用方。
    if let Some(moved) = quarantine_corrupt_journal(&result.user(assets::USER_JOURNAL))? {
        crate::logging::warn(format_args!(
            "user dictionary journal is not a database, moved aside to {}",
            moved.display()
        ));
    }

    let parent = user_data.join("dictionaries");
    sweep_abandoned_stages(&parent, SystemTime::now());

    let marker = result.dictionaries.join(assets::GENERATION_READY);
    if generation_ready(&marker)? {
        return open_ready_generation(result, resources, main_dictionary, english_required);
    }
    // 旧版本曾经把代次目录直接建成最终名字，进程在写入词库或 n-gram 表时被杀会留下一个没有 `.ready` 的半成品。当前流程只写独有的 `.incoming`，所以这种目录不可能是当前准备中的目标；只在目录内容完全由已知代次文件组成时回收，避免误删用户放入的未知文件。
    remove_obviously_incomplete_generation(&result.dictionaries)?;
    // 回收后仍有同名目录（例如含未知文件）时不要让后面的 `rename` 把底层的“目录非空”错误泄露给宿主；重新检查一次，若另一方已经发布就绪代次则直接打开它。
    if fs::symlink_metadata(&result.dictionaries).is_ok() {
        if generation_ready(&marker)? {
            return open_ready_generation(result, resources, main_dictionary, english_required);
        }
        return Err(EngineError::failed(
            diagnostics::INCOMPLETE_RUNTIME_GENERATION,
        ));
    }
    // 不要求英文库的集合有没有它，看资源目录里有没有这一项：符号链接之类也算有，交给下面的复制按原来的方式拒绝。
    let dictionaries = GenerationDictionaries {
        main: main_dictionary,
        english: english_required
            || fs::symlink_metadata(resources.join(assets::ENGLISH_DICTIONARY)).is_ok(),
    };

    fs::create_dir_all(&parent)?;
    // 每次尝试在 `<id>.<随机串>.incoming` 里暂存，目录由 `tempdir_in` 独占新建（同名已存在就换一个名字），两次准备绝不共用一个暂存目录，这是 RP:155-157 独占新建要保证的；名字每次不同，进程在中途被杀留下的暂存目录也就挡不住下一次准备，由 [`sweep_abandoned_stages`] 收拾。出错时 `TempDir` 被丢弃，只删这次自己的目录（RP:174-179）。
    let stage = tempfile::Builder::new()
        .prefix(&format!("{content_id}."))
        .suffix(STAGE_SUFFIX)
        .tempdir_in(&parent)?;
    let staged = (|| -> Result<()> {
        if main_dictionary {
            check_dictionary_format(
                &resources.join(assets::MAIN_DICTIONARY),
                assets::MAIN_DICTIONARY,
            )?;
        }
        for name in dictionaries.names() {
            copy_database(&resources.join(name), &stage.path().join(name))?;
        }
        if main_dictionary {
            merge_split_wubi(resources, &stage.path().join(assets::MAIN_DICTIONARY))?;
        }
        stage_generation_copies(resources, stage.path(), true)?;
        replay_into(&result, stage.path(), dictionaries)?;
        index_reverse_lookup(stage.path(), dictionaries);
        write_private_file(
            &stage.path().join(assets::GENERATION_READY),
            format!("{content_id}\n").as_bytes(),
        )
        .map_err(|_| EngineError::failed(diagnostics::RUNTIME_FINALIZE_FAILED))?;
        // 只把整套做完的目录改名成代次，读的一方要么看不到代次，要么看到带 `.ready` 的完整代次。代次已经存在且非空时改名一定失败（Unix 报 `ENOTEMPTY`/`EEXIST`，Windows 报 `ERROR_DIR_NOT_EMPTY` 或拒绝访问），不会顶掉别人发布的代次。
        fs::rename(stage.path(), &result.dictionaries)?;
        Ok(())
    })();
    match staged {
        Ok(()) => {
            // 目录已经改名成代次，不能再让 `TempDir` 按原路径去删。
            let _ = stage.keep();
            Ok(result)
        }
        Err(error) => {
            drop(stage);
            // 另一个进程同时在准备同一个代次并抢先发布了它（这次的改名因此失败），或者这次停顿太久、暂存目录被当作丢下的清掉了：用已经就绪的那一份，和一开始就看到它一样再回放一遍日志。
            if generation_ready(&marker).unwrap_or(false) {
                return open_ready_generation(result, resources, main_dictionary, english_required);
            }
            Err(error)
        }
    }
}

/// 只读地打开别的进程已经准备好的代次：对 `user_data` 和代次目录没有写权限的宿主用（iOS 键盘没有完全访问时，App Group 只读）。校验与 [`prepare_runtime_paths_for`] 相同，只建可写的 `cache`；`user_data` 和代次一个字节也不写：不清暂存目录、不放回重置途中挪开的词库、不并五笔表、不补 n-gram 表、不建反查索引、不回放日志。
///
/// 代次还没准备、缺了这些步骤要补的东西（重置途中被杀挪开的主库、还没并进来的五笔表、资源目录带着而代次里没有的 n-gram 表），或者主库格式比这个引擎新，都报 `INCOMPLETE_RUNTIME_GENERATION`（格式报格式错误），调用方改用别的布局，而不是带着缺东西的代次建会话。日志不回放：准备这个代次的一方（App、有完全访问的键盘）已经回放过，学习本来也只经能写的一方落进代次。
pub fn open_prepared_runtime_paths_for(
    resources: &Path,
    user_data: &Path,
    cache: &Path,
    content_id: &str,
    schemes: SchemeSet,
) -> Result<RuntimePaths> {
    let main_dictionary = schemes.reads_main_dictionary();
    let english_required = main_dictionary || schemes.requires_english_dictionary();
    if !valid_content_id(content_id) {
        return Err(EngineError::invalid(
            diagnostics::INVALID_RUNTIME_CONTENT_ID,
        ));
    }
    let result = RuntimePaths {
        resources: resources.to_owned(),
        user_data: user_data.to_owned(),
        cache: cache.to_owned(),
        dictionaries: user_data.join("dictionaries").join(content_id),
    };
    result.validate()?;
    let resource_root = weakly_canonical(resources)?;
    let user_root = weakly_canonical(user_data)?;
    let cache_root = weakly_canonical(cache)?;
    if roots_overlap(&resource_root, &user_root)
        || roots_overlap(&resource_root, &cache_root)
        || roots_overlap(&user_root, &cache_root)
    {
        return Err(EngineError::invalid(diagnostics::RUNTIME_ROOTS_OVERLAP));
    }
    reject_redirected_directory(user_data)?;
    reject_redirected_directory(&result.dictionaries)?;
    reject_redirected_directory(cache)?;
    fs::create_dir_all(cache)?;
    reject_redirected_directory(cache)?;
    let incomplete = || EngineError::failed(diagnostics::INCOMPLETE_RUNTIME_GENERATION);
    if !generation_ready(&result.dictionaries.join(assets::GENERATION_READY))? {
        return Err(incomplete());
    }
    if main_dictionary {
        let main_db = result.dictionary(assets::MAIN_DICTIONARY);
        if !is_real_file(&main_db) {
            return Err(incomplete());
        }
        check_dictionary_format(&main_db, assets::MAIN_DICTIONARY)?;
        let wubi = resources.join(assets::WUBI_DICTIONARY);
        // 随包码表里有、工作主词库里还没并进来的五笔表（例如升级后新加的新世纪表）要等能写的一方准备代次时并入，只读的这边不能当它就绪。
        if is_real_file(&wubi) && lacks_split_wubi_tables(&main_db, &wubi)? {
            return Err(incomplete());
        }
    }
    if english_required && !is_real_file(&result.dictionary(assets::ENGLISH_DICTIONARY)) {
        return Err(incomplete());
    }
    // v0.9.265：APK 资产直接 mmap，不要求在代次目录里存在副本。
    if GENERATION_COPIES
        .iter()
        .any(|name| {
            !crate::paths::apk_asset_backed(name)
                && is_real_file(&resources.join(name))
                && !is_real_file(&result.dictionary(name))
        })
    {
        return Err(incomplete());
    }
    Ok(result)
}

/// 代次目录里是不是一个普通文件的 `.ready`。目录、设备或符号链接不算完成的代次，也不跟随、不去替换它所在的代次。
fn generation_ready(marker: &Path) -> Result<bool> {
    match fs::symlink_metadata(marker) {
        Ok(metadata) if metadata.file_type().is_file() => Ok(true),
        Ok(_) => Err(EngineError::failed(
            diagnostics::INCOMPLETE_RUNTIME_GENERATION,
        )),
        Err(error) if error.kind() == ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error.into()),
    }
}

/// 打开已经就绪的代次：放回重置途中被杀时挪开的词库，检查要求的词库副本都在，补上五笔表、反查索引和后来才随资源发布的 n-gram 表，再把当前日志回放一遍。不要求的英文库在不在，以代次准备时有没有复制它为准。
fn open_ready_generation(
    result: RuntimePaths,
    resources: &Path,
    main_dictionary: bool,
    english_required: bool,
) -> Result<RuntimePaths> {
    // 重置途中被杀时词库可能还挪在备份里，先放回来再看在不在，见 `restore_interrupted_reset`。
    if main_dictionary {
        restore_interrupted_reset(&result.dictionary(assets::MAIN_DICTIONARY));
        if !is_real_file(&result.dictionary(assets::MAIN_DICTIONARY)) {
            return Err(EngineError::failed(
                diagnostics::INCOMPLETE_RUNTIME_GENERATION,
            ));
        }
    }
    restore_interrupted_reset(&result.dictionary(assets::ENGLISH_DICTIONARY));
    let english = is_real_file(&result.dictionary(assets::ENGLISH_DICTIONARY));
    if english_required && !english {
        return Err(EngineError::failed(
            diagnostics::INCOMPLETE_RUNTIME_GENERATION,
        ));
    }
    let dictionaries = GenerationDictionaries {
        main: main_dictionary,
        english,
    };
    // 拆分五笔码表之后准备的代次也要有五笔表；表已在时这一步只读不写。没有工作主词库的代次没有地方放五笔表。
    if main_dictionary {
        // 代次里的主库副本带着来源文件的 `metadata`。就绪的代次可能是更新的引擎用更新格式的词库准备的（宿主降级后仍选着那份下载的词库更新），这里不查，会话就会照旧格式去读它。
        check_dictionary_format(
            &result.dictionary(assets::MAIN_DICTIONARY),
            assets::MAIN_DICTIONARY,
        )?;
        merge_split_wubi(resources, &result.dictionary(assets::MAIN_DICTIONARY))?;
    }
    // A host can switch back to a previously prepared generation. Replay the current journal again so changes learned on a newer generation survive that switch (RP:143-144).
    replay_into(&result, &result.dictionaries, dictionaries)?;
    // 旧版本准备的代次没有反查索引，重新打开时补上；已有索引时只读一次 schema。
    index_reverse_lookup(&result.dictionaries, dictionaries);
    stage_generation_copies(resources, &result.dictionaries, false)?;
    Ok(result)
}

/// 清掉 `dictionaries` 下被丢下的暂存目录：准备途中被杀的进程留下的 `<id>.<随机串>.incoming`、旧版本固定名字的 `<id>.incoming`，以及上一次清理没删完的 `.removing`。每次准备都先做一遍，出什么错都不影响准备本身。
///
/// 暂存目录本身和里面每一项最近一次修改都早于 [`ABANDONED_STAGE_AGE`] 才算被丢下。不是自己的暂存目录无从判断主人是否还活着：引擎不能用文件锁（只有 client-base 知道 Android 上怎么锁，引擎不依赖它），进程号在 Linux 的不同 PID 命名空间之间、iOS 沙盒的 App 与扩展之间都不可靠，只剩“多久没写”这一条。被丢下的目录先改名成 `.removing` 认领再删：万一主人只是停顿太久（iOS 把 App 挂起在准备中途），它之后的写入和改名找不到原路径，只会让那次准备失败，不会把删到一半的目录发布成代次。
fn sweep_abandoned_stages(parent: &Path, now: SystemTime) {
    let Ok(entries) = fs::read_dir(parent) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        let path = entry.path();
        if is_stage_name(name, CLAIMED_STAGE_SUFFIX) {
            // 已经认领的目录不会再被谁发布，不必等它变旧。
            if is_real_directory(&path) {
                let _ = fs::remove_dir_all(&path);
            }
            continue;
        }
        if !is_stage_name(name, STAGE_SUFFIX) || !abandoned(&path, now) {
            continue;
        }
        let mut claimed = name[..name.len() - STAGE_SUFFIX.len()].to_owned();
        claimed.push_str(CLAIMED_STAGE_SUFFIX);
        let claimed = parent.join(claimed);
        // Windows 上目录里还有打开的文件时改名失败，跳过即可。
        if fs::rename(&path, &claimed).is_ok() {
            let _ = fs::remove_dir_all(&claimed);
        }
    }
}

/// `<id><suffix>` 或 `<id>.<字母数字><suffix>`，`<id>` 是合法的代次 id。
fn is_stage_name(name: &str, suffix: &str) -> bool {
    let Some(stem) = name.strip_suffix(suffix) else {
        return false;
    };
    let (content_id, attempt) = match stem.split_once('.') {
        Some((content_id, attempt)) => (content_id, Some(attempt)),
        None => (stem, None),
    };
    valid_content_id(content_id)
        && attempt.is_none_or(|attempt| {
            !attempt.is_empty() && attempt.bytes().all(|byte| byte.is_ascii_alphanumeric())
        })
}

/// 暂存目录（不是符号链接）和里面每一项的修改时间都早于 `now - ABANDONED_STAGE_AGE`。读不到时间、时间在将来、或者读的同时有项目消失，都当作还有人在写。
fn abandoned(stage: &Path, now: SystemTime) -> bool {
    let Some(cutoff) = now.checked_sub(ABANDONED_STAGE_AGE) else {
        return false;
    };
    let untouched = |path: &Path| {
        fs::symlink_metadata(path)
            .and_then(|metadata| metadata.modified())
            .is_ok_and(|modified| modified < cutoff)
    };
    if !is_real_directory(stage) || !untouched(stage) {
        return false;
    }
    let Ok(entries) = fs::read_dir(stage) else {
        return false;
    };
    entries
        .into_iter()
        .all(|entry| entry.is_ok_and(|entry| untouched(&entry.path())))
}

fn is_real_directory(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|metadata| metadata.file_type().is_dir())
        .unwrap_or(false)
}

/// 回收旧版本留下的最终名字半成品。当前准备流程先写独有的 `.incoming`，再一次性改名并且先写 `.ready`，因此没有 `.ready` 的目录只可能来自旧流程或异常退出。未知文件一律保留并让调用方报告不完整，避免把用户文件当作词库删除。
fn remove_obviously_incomplete_generation(path: &Path) -> io::Result<()> {
    if !is_real_directory(path) {
        return Ok(());
    }
    let entries: Vec<_> = fs::read_dir(path)?.collect::<io::Result<Vec<_>>>()?;
    if entries.is_empty()
        || entries.iter().any(|entry| {
            let name = entry.file_name();
            let name = name.to_string_lossy();
            name == assets::GENERATION_READY
                || !entry.file_type().is_ok_and(|kind| kind.is_file())
                || ![
                    assets::MAIN_DICTIONARY,
                    assets::ENGLISH_DICTIONARY,
                    assets::BIGRAM_TABLE,
                    assets::TRIGRAM_TABLE,
                ]
                .contains(&name.as_ref())
        })
    {
        return Ok(());
    }
    fs::remove_dir_all(path)
}

fn valid_content_id(content_id: &str) -> bool {
    !content_id.is_empty()
        && content_id.len() <= MAX_CONTENT_ID_LENGTH
        && content_id
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b'_')
}

/// 代次里有哪些词库工作副本。有 `msime-pinyin.db` 时一定有 `msime-english.db`（读主库的方案集合也要求英文库）；只有不要求英文库、资源目录又没带它的集合，两者都没有。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct GenerationDictionaries {
    main: bool,
    english: bool,
}

impl GenerationDictionaries {
    fn names(self) -> impl Iterator<Item = &'static str> {
        [
            (self.main, assets::MAIN_DICTIONARY),
            (self.english, assets::ENGLISH_DICTIONARY),
        ]
        .into_iter()
        .filter_map(|(present, name)| present.then_some(name))
    }
}

/// Replay the journal of `paths` into the dictionaries in `generation`; any failed row or error refuses the generation. 没有 `msime-pinyin.db` 的代次只回放英文行，两个库都没有的代次什么也不回放。
fn replay_into(
    paths: &RuntimePaths,
    generation: &Path,
    dictionaries: GenerationDictionaries,
) -> Result<()> {
    let journal = paths.user(assets::USER_JOURNAL);
    let english = generation.join(assets::ENGLISH_DICTIONARY);
    let replayed = if dictionaries.main && dictionaries.english {
        replay(
            &journal,
            &generation.join(assets::MAIN_DICTIONARY),
            &english,
        )
    } else if dictionaries.main {
        replay_without_english(&journal, &generation.join(assets::MAIN_DICTIONARY))
    } else if dictionaries.english {
        replay_english(&journal, &english)
    } else {
        return Ok(());
    };
    if replayed.failed != 0 || !replayed.error.is_empty() {
        return Err(EngineError::failed(format!(
            "{}{}",
            diagnostics::RUNTIME_REPLAY_FAILED,
            replayed.error
        )));
    }
    Ok(())
}

/// 给代次里每个词库副本（没有主库时只有英文词库，或者一个也没有）补上五笔反查索引（见 `wubi::provider::ensure_reverse_indexes`）。代次是用户可写的副本，资源目录保持只读、原样；索引不进日志，也不影响词库状态的摘要。
///
/// 只是提速，从不失败：建索引要写盘（约 1.3 MB 加回滚日志），磁盘满、文件只读或被别的进程长时间锁住时记一条日志、照常用没有索引的副本，反查仍然正确，只是慢。这里报错会让宿主起不来。新词库在 dict-builder 里就带着同名索引，这里只为旧词库和旧代次补建。
fn index_reverse_lookup(generation: &Path, dictionaries: GenerationDictionaries) {
    for name in dictionaries.names() {
        let database = generation.join(name);
        let indexed = open_database(&database, OpenFlags::SQLITE_OPEN_READ_WRITE)
            .and_then(|connection| ensure_reverse_indexes(&connection).map_err(Into::into));
        if let Err(error) = indexed {
            crate::logging::warn(format_args!(
                "wubi reverse lookup index unavailable in {}, lookups stay unindexed: {error}",
                database.display()
            ));
        }
    }
}

/// Copy through the SQLite backup API, which includes committed WAL content that a plain file copy of a live database would lose (RP:38-55).
fn copy_database(source: &Path, target: &Path) -> Result<()> {
    if !is_real_file(source) {
        return Err(EngineError::failed(format!(
            "{}{}",
            diagnostics::RUNTIME_COPY_FAILED,
            source.display()
        )));
    }
    let copied = (|| -> rusqlite::Result<StepResult> {
        let source = crate::paths::sqlite_read_only_path_no_follow(source)
            .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
        let target = crate::paths::sqlite_path_no_follow(target)
            .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
        let input = Connection::open_with_flags(
            &source,
            OpenFlags::SQLITE_OPEN_READ_ONLY
                | OpenFlags::SQLITE_OPEN_NOFOLLOW
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        let mut output = Connection::open_with_flags(
            &target,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_CREATE
                | OpenFlags::SQLITE_OPEN_NOFOLLOW
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        // runtime_paths.cpp:43-44 set no busy timeout on either side; rusqlite would otherwise add a 5 s wait the reference never had.
        input.busy_timeout(std::time::Duration::ZERO)?;
        output.busy_timeout(std::time::Duration::ZERO)?;
        let backup = Backup::new(&input, &mut output)?;
        backup.step(-1)
    })();
    if !matches!(copied, Ok(StepResult::Done)) {
        return Err(EngineError::failed(format!(
            "{}{}",
            diagnostics::RUNTIME_COPY_FAILED,
            source.display()
        )));
    }
    Ok(())
}

pub(super) fn copy_private_file(source: &Path, target: &Path) -> io::Result<u64> {
    let mut input = crate::paths::open_file_no_follow(source)?;
    let mut output = create_private_file(target)?;
    let copied = copy_by_read_write(&mut input, &mut output)?;
    output.sync_all()?;
    Ok(copied)
}

/// 只用 read 和 write 在两个文件之间拷贝。
///
/// `io::copy` 和 `fs::copy` 在 Linux（包括 OpenHarmony）上遇到文件对文件会先用 `copy_file_range`、`sendfile` 交给内核拷贝，系统调用失败时才退回读写。鸿蒙输入法处于基础访问模式时，键盘进程有 seccomp 系统调用白名单，白名单外的调用不返回错误，而是让内核以 SIGSYS 直接杀掉进程，标准库来不及退回，键盘就弹不出来。引擎在键盘进程里建词库代次，所以这里显式读写。
fn copy_by_read_write(input: &mut fs::File, output: &mut fs::File) -> io::Result<u64> {
    let mut buffer = vec![0u8; 256 * 1024];
    let mut copied: u64 = 0;
    loop {
        let read = match input.read(&mut buffer) {
            Ok(0) => return Ok(copied),
            Ok(read) => read,
            Err(error) if error.kind() == ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        };
        output.write_all(&buffer[..read])?;
        copied += read as u64;
    }
}

fn create_private_file(path: &Path) -> io::Result<fs::File> {
    let mut options = OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;
        options.custom_flags(FILE_FLAG_OPEN_REPARSE_POINT);
    }
    options.open(path)
}

fn write_private_file(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut output = create_private_file(path)?;
    io::Write::write_all(&mut output, bytes)?;
    output.sync_all()?;
    Ok(())
}

/// 资源目录不带 `msime-wubi.db`、五笔码表来自宿主另行下载的那份 `wubi`（`EngineOptions::wubi_dictionary`，macOS 的 `wubi` 资源包）时，把它并进代次的工作主词库，再回放一遍日志：准备代次时码表还不在，日志里的五笔行被跳过（`replay`），并进来之后才有地方写。返回是否并入了码表。
///
/// `wubi` 里的五笔表工作主词库都已经有了、代次就是资源目录（只读布局）、没有工作主词库（不读拼音库的版本），或者 `wubi` 不是普通文件 `msime-wubi.db` 时什么也不做。逐表判断：代次是用旧的码表准备的（有 `wubi86`/`wubi98`、没有 `wubixsj`），之后下载的码表带着新世纪表时只并入这一张，已有的表和学到的权重不动。表都在时只读两个文件的 schema，所以每次建会话都调用也不贵。
///
/// 并表和回放不在同一个事务里：并进来的表先提交，回放另开连接。所以并表时在同一个事务里留下 [`WUBI_REPLAY_PENDING`]，回放成功后才删掉；回放失败（另一个进程占着写锁超时等）时下一次建会话看到它，表都在了也再回放一遍，日志里这几张表的学习和个人词不会一直写不进去。
pub(crate) fn merge_downloaded_wubi(paths: &RuntimePaths, wubi: &Path) -> Result<bool> {
    let Some(lacking) = downloaded_wubi_work(paths, wubi)? else {
        return Ok(false);
    };
    let Some(directory) = wubi.parent() else {
        return Ok(false);
    };
    let main_db = paths.dictionary(assets::MAIN_DICTIONARY);
    if lacking {
        merge_split_wubi_marked(directory, &main_db, true)?;
    }
    // 有工作主词库的代次一定也有英文库（读主库的集合要求它）。
    let dictionaries = GenerationDictionaries {
        main: true,
        english: true,
    };
    replay_into(paths, &paths.dictionaries, dictionaries)?;
    // 删不掉标记只是下一次建会话再回放一遍：回放按日志重写，结果相同。所以只记下来，不当作并表失败，照常建反查索引、报告已并入。
    if let Err(error) =
        open_database(&main_db, OpenFlags::SQLITE_OPEN_READ_WRITE).and_then(|connection| {
            connection
                .execute_batch(&format!("DROP TABLE IF EXISTS \"{WUBI_REPLAY_PENDING}\""))
                .map_err(Into::into)
        })
    {
        crate::logging::warn(format_args!(
            "wubi replay marker not dropped, the next session replays again: {error}"
        ));
    }
    index_reverse_lookup(&paths.dictionaries, dictionaries);
    Ok(true)
}

/// [`merge_downloaded_wubi`] 对 `wubi` 要做的事：`None` 是什么也不做（条件见那里）；`Some(true)` 是还缺表，要并表再回放；`Some(false)` 是表都在、只是上一次的回放没做完（[`WUBI_REPLAY_PENDING`]），要再回放。只读两个文件的 schema。
fn downloaded_wubi_work(paths: &RuntimePaths, wubi: &Path) -> Result<Option<bool>> {
    let main_db = paths.dictionary(assets::MAIN_DICTIONARY);
    if paths.dictionaries == paths.resources
        || !is_real_file(&main_db)
        || wubi.file_name() != Some(std::ffi::OsStr::new(assets::WUBI_DICTIONARY))
        || !is_real_file(wubi)
        || wubi.parent().is_none()
    {
        return Ok(None);
    }
    let mut present = tables_present(
        &main_db,
        &[
            SPLIT_WUBI_TABLES[0],
            SPLIT_WUBI_TABLES[1],
            SPLIT_WUBI_TABLES[2],
            WUBI_REPLAY_PENDING,
        ],
    )
    .map_err(|error| {
        EngineError::failed(format!("cannot read {}: {error}", assets::MAIN_DICTIONARY))
    })?;
    let pending = present.contains(&WUBI_REPLAY_PENDING);
    present.retain(|table| *table != WUBI_REPLAY_PENDING);
    let lacking = lacks_offered_tables(&present, wubi);
    Ok((pending || lacking).then_some(lacking))
}

/// [`merge_downloaded_wubi`] 对 `wubi` 还有没有事要做（并表或回放）。为假时它只做几次 schema 读取，在输入线程上调用也不贵；为真时那是几十秒级的写入（安卓模拟器上 142 MB 的码表要 18–25 秒），宿主应在输入线程之外做完。主词库读不了是错误。
pub(crate) fn downloaded_wubi_pending(paths: &RuntimePaths, wubi: &Path) -> Result<bool> {
    Ok(downloaded_wubi_work(paths, wubi)?.is_some())
}

/// `database` 里有 [`SPLIT_WUBI_TABLES`] 中的哪几张表。
fn split_wubi_tables(database: &Path) -> rusqlite::Result<Vec<&'static str>> {
    tables_present(database, &SPLIT_WUBI_TABLES)
}

/// `database` 里有 `tables` 中的哪几张表，只读打开。
fn tables_present(database: &Path, tables: &[&'static str]) -> rusqlite::Result<Vec<&'static str>> {
    let path = crate::paths::sqlite_read_only_path_no_follow(database)
        .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
    let connection = Connection::open_with_flags(
        &path,
        OpenFlags::SQLITE_OPEN_READ_ONLY
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )?;
    let mut present = Vec::new();
    for table in tables {
        let exists: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name=?1)",
            [table],
            |row| row.get(0),
        )?;
        if exists {
            present.push(*table);
        }
    }
    Ok(present)
}

/// 工作主词库 `main_db` 是否还缺下载的码表 `wubi` 里有的五笔表。一张五笔表都没有时为真，不看 `wubi`（与并入时一样，读不了它由并入去报告）；三张都在时为假；只有一部分时看 `wubi` 里有没有它缺的那几张，`wubi` 读不了按不缺算。主词库读不了是错误。
pub(crate) fn lacks_split_wubi_tables(main_db: &Path, wubi: &Path) -> Result<bool> {
    let present = split_wubi_tables(main_db).map_err(|error| {
        EngineError::failed(format!("cannot read {}: {error}", assets::MAIN_DICTIONARY))
    })?;
    Ok(lacks_offered_tables(&present, wubi))
}

/// [`lacks_split_wubi_tables`] 的判断，`present` 是工作主词库里已有的五笔表。
fn lacks_offered_tables(present: &[&str], wubi: &Path) -> bool {
    if present.is_empty() {
        return true;
    }
    if present.len() == SPLIT_WUBI_TABLES.len() {
        return false;
    }
    split_wubi_tables(wubi)
        .map(|offered| offered.iter().any(|table| !present.contains(table)))
        .unwrap_or(false)
}

/// 词库发布把五笔码表单独放在只读的 `msime-wubi.db` 里，`msime-pinyin.db` 不再含 `wubi86`/`wubi98`/`wubixsj`。五笔的学习调序、删词、个人词典编辑与日志回放都写代次里的工作主词库，五笔 provider 也从它读，所以准备代次（以及重置学习数据）时把这些表连同索引并回工作副本：读写落在同一个文件上，学到的权重立即可见。逐表处理：资源目录没有 `msime-wubi.db`（旧的合并发布）时不动；`msime-wubi.db` 里没有的表（旧的发布没有 `wubixsj`）跳过；工作副本里已有的同名表不动，只补缺的那几张。
pub(crate) fn merge_split_wubi(resources: &Path, main_db: &Path) -> Result<()> {
    merge_split_wubi_marked(resources, main_db, false)
}

/// [`merge_split_wubi`]；`mark_replay` 为真且确实并进了表时，在同一个事务里建 [`WUBI_REPLAY_PENDING`]，由调用方回放成功后删掉。
fn merge_split_wubi_marked(resources: &Path, main_db: &Path, mark_replay: bool) -> Result<()> {
    let source = resources.join(assets::WUBI_DICTIONARY);
    if !is_real_file(&source) {
        return Ok(());
    }
    check_dictionary_format(&source, assets::WUBI_DICTIONARY)?;
    let merged = (|| -> rusqlite::Result<()> {
        let source = crate::paths::sqlite_read_only_path_no_follow(&source)
            .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
        let main_db = crate::paths::sqlite_path_no_follow(main_db)
            .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
        let input = Connection::open_with_flags(
            &source,
            OpenFlags::SQLITE_OPEN_READ_ONLY
                | OpenFlags::SQLITE_OPEN_NOFOLLOW
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        let mut output = Connection::open_with_flags(
            &main_db,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_NOFOLLOW
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        input.busy_timeout(std::time::Duration::ZERO)?;
        output.busy_timeout(std::time::Duration::ZERO)?;
        let transaction = output.transaction()?;
        let mut added = false;
        for table in SPLIT_WUBI_TABLES {
            let present: bool = transaction.query_row(
                "SELECT EXISTS(SELECT 1 FROM main.sqlite_master WHERE type='table' AND name=?1)",
                [table],
                |row| row.get(0),
            )?;
            if present {
                continue;
            }
            // 先建表（`UNIQUE` 约束的自动索引随表建立），灌完数据再建显式索引。
            let schema = input
                .prepare("SELECT sql FROM sqlite_master WHERE tbl_name=?1 AND sql IS NOT NULL ORDER BY type='index', rowid")?
                .query_map([table], |row| row.get::<_, String>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            let Some((create, indexes)) = schema.split_first() else {
                continue;
            };
            transaction.execute_batch(create)?;
            let mut select = input.prepare(&format!("SELECT rowid,* FROM \"{table}\""))?;
            let columns: Vec<String> = select
                .column_names()
                .map(|name| format!("\"{name}\""))
                .collect();
            let placeholders = vec!["?"; columns.len()].join(",");
            // 保留 rowid：反查五笔编码时用 rowid 作最后的排序键。
            let mut insert = transaction.prepare(&format!(
                "INSERT INTO \"{table}\"({}) VALUES({placeholders})",
                columns.join(",")
            ))?;
            let mut rows = select.query([])?;
            while let Some(row) = rows.next()? {
                let values = (0..columns.len())
                    .map(|index| row.get::<_, rusqlite::types::Value>(index))
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                insert.execute(rusqlite::params_from_iter(values))?;
            }
            for index in indexes {
                transaction.execute_batch(index)?;
            }
            transaction.execute_batch(&format!("ANALYZE \"{table}\""))?;
            added = true;
        }
        if mark_replay && added {
            transaction.execute_batch(&format!(
                "CREATE TABLE IF NOT EXISTS \"{WUBI_REPLAY_PENDING}\"(pending INTEGER)"
            ))?;
        }
        transaction.commit()
    })();
    merged.map_err(|_| {
        EngineError::failed(format!(
            "{}{}",
            diagnostics::RUNTIME_COPY_FAILED,
            source.display()
        ))
    })
}

/// 资源目录里的主库或五笔库在复制、合并进代次之前先查文件内版本（[`crate::format::check_format_version`]）：比这个引擎新的格式拒绝，旧格式和没有 `metadata` 表的旧发布照常使用。`name` 只用于错误信息。文件不在、打不开或不是数据库时这里不报错，复制与合并照原来的方式报告它。
pub(crate) fn check_dictionary_format(path: &Path, name: &str) -> Result<()> {
    let Ok(resolved) = crate::paths::sqlite_read_only_path_no_follow(path) else {
        return Ok(());
    };
    let Ok(connection) = Connection::open_with_flags(
        &resolved,
        OpenFlags::SQLITE_OPEN_READ_ONLY
            | OpenFlags::SQLITE_OPEN_NOFOLLOW
            | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    ) else {
        return Ok(());
    };
    // 与 `copy_database` 一样不等锁：资源文件没有写者，读不了就交给后面的步骤报告。
    if connection.busy_timeout(Duration::ZERO).is_err() {
        return Ok(());
    }
    match crate::format::check_format_version(&connection, name) {
        Ok(_) | Err(EngineError::Sqlite(_)) => Ok(()),
        Err(error) => Err(error),
    }
}

/// 只读布局（代次目录就是资源目录，网页引擎、后端和部分测试这样用）没有准备代次这一步，建会话时在这里查主库和五笔库的文件内版本，规则与准备代次时相同。其他布局什么也不做：它们的文件在准备代次时已经查过。
pub(crate) fn check_read_only_layout(paths: &RuntimePaths) -> Result<()> {
    if paths.dictionaries != paths.resources {
        return Ok(());
    }
    for name in [assets::MAIN_DICTIONARY, assets::WUBI_DICTIONARY] {
        check_dictionary_format(&paths.dictionary(name), name)?;
    }
    Ok(())
}

/// 把资源带的可选 n-gram 表复制进代次。已就绪的代次也会以 `replace_existing` 为假调用它：后来的版本才开始发布的表不用换代次就能补上，会话可能已经映射着的那张保持不动（RP:76-90）。
///
/// 每张表先写进这次尝试独有的 `<表名>.<随机串>.incoming`（独占新建，重名就换一个），落盘后再改名就位：会话可能映射着旧文件，映射下面的表写到一半就是崩溃而不是查不到（RP:62-63）。以前用固定的 `<表名>.incoming`，两个进程同时补同一张表时，一方会删掉另一方正在写的文件，再把对方写到一半的副本改名就位。几方同时补同一张表时，后改名的一方在 Unix 上以同样的字节替换前一方的文件（映射着前一份的会话不受影响）；Windows 上目标被映射时改名失败，这时目标已经是完整的表，丢掉自己的副本即可。
pub(super) fn stage_generation_copies(
    resources: &Path,
    generation: &Path,
    replace_existing: bool,
) -> Result<()> {
    sweep_abandoned_copies(generation, SystemTime::now());
    for name in GENERATION_COPIES {
        // v0.9.265：APK 内未压缩资产由读者直接 mmap 切片，代次目录不再复制大文件。
        if crate::paths::apk_asset_backed(name) {
            continue;
        }
        let source = resources.join(name);
        if !is_real_file(&source) {
            continue;
        }
        let target = generation.join(name);
        if !replace_existing && is_real_file(&target) {
            continue;
        }
        let mut input = crate::paths::open_file_no_follow(&source)?;
        // 出错时丢弃 `TempPath` 会删掉这次自己的临时文件。写入句柄在块结束时关闭，Windows 不能改名打开着的文件。
        let incoming = {
            let (mut output, incoming) = tempfile::Builder::new()
                .prefix(&format!("{name}."))
                .suffix(STAGE_SUFFIX)
                .make_in(generation, create_private_file)?
                .into_parts();
            copy_by_read_write(&mut input, &mut output)?;
            output.sync_all()?;
            incoming
        };
        match fs::rename(&incoming, &target) {
            Ok(()) => {
                // 文件已经改名就位，不能再让 `TempPath` 按原路径去删。
                let _ = incoming.keep();
            }
            Err(_) if !replace_existing && is_real_file(&target) => {}
            Err(error) => return Err(error.into()),
        }
    }
    Ok(())
}

/// 删掉代次目录里一小时没被写过的 n-gram 临时副本：准备途中被杀的进程留下的 `<表名>.<随机串>.incoming`，以及旧版本固定名字的 `<表名>.incoming`。判据与 [`sweep_abandoned_stages`] 相同；文件按路径删除，主人若其实还活着，之后的改名找不到原路径，只会让那次准备失败，已就位的表不受影响。出什么错都不影响准备本身。
fn sweep_abandoned_copies(generation: &Path, now: SystemTime) {
    let Some(cutoff) = now.checked_sub(ABANDONED_STAGE_AGE) else {
        return;
    };
    let Ok(entries) = fs::read_dir(generation) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        if !name.to_str().is_some_and(is_copy_name) {
            continue;
        }
        let path = entry.path();
        let stale = fs::symlink_metadata(&path).is_ok_and(|metadata| {
            metadata.file_type().is_file()
                && metadata.modified().is_ok_and(|modified| modified < cutoff)
        });
        if stale {
            let _ = fs::remove_file(&path);
        }
    }
}

/// `<表名>.incoming` 或 `<表名>.<字母数字>.incoming`，表名是 [`GENERATION_COPIES`] 之一。
fn is_copy_name(name: &str) -> bool {
    let Some(stem) = name.strip_suffix(STAGE_SUFFIX) else {
        return false;
    };
    GENERATION_COPIES.iter().any(|copy| {
        stem == *copy
            || stem
                .strip_prefix(copy)
                .and_then(|rest| rest.strip_prefix('.'))
                .is_some_and(|attempt| {
                    !attempt.is_empty() && attempt.bytes().all(|byte| byte.is_ascii_alphanumeric())
                })
    })
}

fn is_real_file(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .map(|metadata| metadata.file_type().is_file())
        .unwrap_or(false)
}

/// `std::filesystem::weakly_canonical`: the longest existing prefix resolved through symlinks, the rest appended with `.` and `..` folded lexically, so roots that do not exist yet compare by what they will resolve to. No crate resolves symlinks for a partly missing path, which the overlap check needs (a symlinked resource alias must still be caught).
pub(super) fn weakly_canonical(path: &Path) -> Result<PathBuf> {
    let components: Vec<Component<'_>> = path.components().collect();
    for split in (1..=components.len()).rev() {
        let head: PathBuf = components[..split].iter().collect();
        match head.canonicalize() {
            Ok(mut resolved) => {
                append_lexically(&mut resolved, &components[split..]);
                return Ok(resolved);
            }
            Err(error) if error.kind() == ErrorKind::NotFound => {}
            Err(error) => return Err(error.into()),
        }
    }
    let mut resolved = PathBuf::new();
    append_lexically(&mut resolved, &components);
    Ok(resolved)
}

fn append_lexically(base: &mut PathBuf, rest: &[Component<'_>]) {
    for component in rest {
        match component {
            Component::CurDir => {}
            Component::ParentDir => {
                base.pop();
            }
            other => base.push(other),
        }
    }
}

fn reject_redirected_directory(path: &Path) -> std::io::Result<()> {
    for ancestor in path.ancestors() {
        match fs::symlink_metadata(ancestor) {
            Ok(metadata) if metadata.file_type().is_symlink() => {
                if crate::paths::is_trusted_system_alias(ancestor) {
                    continue;
                }
                return Err(std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "runtime directory has a symbolic-link ancestor",
                ));
            }
            Ok(metadata) if !metadata.is_dir() => {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::NotADirectory,
                    "runtime directory parent is not a directory",
                ));
            }
            Ok(_) => {}
            Err(error) if error.kind() == ErrorKind::NotFound => {}
            Err(error) => return Err(error),
        }
    }
    Ok(())
}

/// One root contains the other, compared by whole components (RP:34-37).
pub(super) fn roots_overlap(first: &Path, second: &Path) -> bool {
    first.starts_with(second) || second.starts_with(first)
}


