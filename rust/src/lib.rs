//! milanime 的 Rust 侧：JNI 导出层。
//!
//! 所有 JNI 函数都只做“类型转换 + 转发”，真正的逻辑在 engine.rs（msime-engine 适配层）。
//! 边界约定：只传 UTF-8 字符串和字符串数组（Java String / String[]），不传复杂对象。
//!
//! 导出接口全部沿用字符串/字符串数组/布尔/整数边界约定：init / prepare / reset / shutdown、
//! 按键与选词快照（pushKeySnapshot / selectSnapshot / snapshot，快照第 4 槽直接携带错音提示）、
//! 学习与模式开关、纠错探测（probeAutoCorrection）、整句重排轮询等；
//! 旧的滑行批量接口（pushSequenceSnapshot）与独立 probeCorrections 已随对应宿主路径移除。

pub mod abbrev_phrase;
pub(crate) mod candidate_hygiene;
pub mod candidate_policy;
pub mod candidate_ranker;
pub mod correction;
pub mod cuoyin;
pub mod context_rules;
pub mod context_charlm;
pub mod context_reranker;
pub mod correction_merge;
pub mod engine;
pub(crate) mod engine_policy;
pub(crate) mod host_policy;
pub(crate) mod learning_store;
pub mod typed_history;
pub mod place_names;
pub mod rerank;
pub mod scheme;
pub mod symbol_names;
pub mod word_attrs;

use jni::errors::{Result as JniResult, ThrowRuntimeExAndDefault};
use jni::objects::{JClass, JObjectArray, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong, jobjectArray};
use jni::{Env, EnvUnowned};

/// 把 Rust 字符串数组转成 Java 的 String[]（UTF-8 / MUTF-8 由 jni 负责编码转换）。
/// 在独立 JNI 局部帧内逐个构造元素字符串：循环产生的临时局部引用随 pop 一次性释放，
/// 只把最终数组提升到调用方帧，避免候选较多或异常路径时引用表压力与泄漏。
fn to_string_array(env: &mut Env, items: &[String]) -> JniResult<jobjectArray> {
    let arr = env.with_local_frame_returning_local::<_, JObjectArray<JString>, jni::errors::Error>(items.len() + 4, |env| {
        // 先用空串填出指定长度的数组，再逐个写入元素
        let initial = JString::from_str(env, "")?;
        let arr = JObjectArray::<JString>::new(env, items.len(), &initial)?;
        for (i, item) in items.iter().enumerate() {
            let element = JString::from_str(env, item)?;
            arr.set_element(env, i, &element)?;
        }
        Ok::<_, jni::errors::Error>(arr)
    })?;
    Ok(arr.as_raw() as jobjectArray)
}

/// init(dict_dir: String) -> Boolean
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_init<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dict_dir: JString<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> JniResult<jboolean> {
            let dir = dict_dir.try_to_string(env)?;
            let ok = engine::init(&dir);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        // 出错或 panic 时按策略抛 RuntimeException 给 Kotlin，并返回默认值 JNI_FALSE(0)
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// prepare(dict_dir: String) -> Boolean：后台准备运行目录/代次（不创建会话）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_prepare<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    dict_dir: JString<'local>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> JniResult<jboolean> {
            let dir = dict_dir.try_to_string(env)?;
            let ok = engine::prepare(&dir);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// reset()
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_reset<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::reset();
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setContextPredictions(words: Array<String>)：同步本机上下文预测候选，供 Rust CandidateRanker 排序
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setContextPredictions<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    words: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            let len = words.len(env)?;
            let mut list = Vec::with_capacity(len);
            for i in 0..len {
                let item = words.get_element(env, i)?;
                let word = item.try_to_string(env)?;
                if !word.is_empty() {
                    list.push(word);
                }
            }
            engine::set_context_predictions(list);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// setCorrectionWords(preedit: String, words: Array<String>)：同步宿主异步探测到的纠错候选
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setCorrectionWords<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    preedit: JString<'local>,
    words: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            let p = preedit.try_to_string(env)?;
            let len = words.len(env)?;
            let mut list = Vec::with_capacity(len);
            for i in 0..len {
                let item = words.get_element(env, i)?;
                let word = item.try_to_string(env)?;
                if !word.is_empty() && !list.contains(&word) {
                    list.push(word);
                }
            }
            engine::set_correction_words(p, list);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// setTypedHistory(entries: Array<String>)：全量同步已上屏记忆（每项 `key\u0001text`）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setTypedHistory<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    entries: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            let len = entries.len(env)?;
            let mut list = Vec::with_capacity(len);
            for i in 0..len {
                let item = entries.get_element(env, i)?;
                let entry = item.try_to_string(env)?;
                if !entry.is_empty() {
                    list.push(entry);
                }
            }
            engine::set_typed_history(list);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// rememberTypedHistory(preedit: String, text: String)：增量记录一次上屏
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_rememberTypedHistory<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    preedit: JString<'local>,
    text: JString<'local>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            let p = preedit.try_to_string(env)?;
            let t = text.try_to_string(env)?;
            engine::remember_typed_history(p, t);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// setTypedHistoryAllowed(allowed: Boolean)：私有输入或关闭学习时禁用已上屏记忆提升
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setTypedHistoryAllowed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    allowed: jboolean,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::set_typed_history_allowed(allowed != JNI_FALSE);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setPredictionAllowed(allowed: Boolean)：临时开关联想（英文模式关闭）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setPredictionAllowed<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    allowed: jboolean,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::set_prediction_allowed(allowed != JNI_FALSE);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setLearningEnabled(enabled: Boolean) -> Boolean：临时静音/恢复学习写入（私有输入不重建会话、排序不变）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setLearningEnabled<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    enabled: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            let ok = engine::set_learning_enabled(enabled != JNI_FALSE);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setAutocorrectEnabled(enabled: Boolean) -> Boolean：开关拼音自动纠错（重建会话）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setAutocorrectEnabled<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    enabled: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            let ok = engine::set_autocorrect_enabled(enabled != JNI_FALSE);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setFuzzyEnabled(enabled: Boolean) -> Boolean：开关全拼模糊音（重建会话）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setFuzzyEnabled<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    enabled: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            let ok = engine::set_fuzzy_enabled(enabled != JNI_FALSE);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// pruneLearning() -> Long：学习库超过 20 万条或 20MB 时清理旧记录并重建会话；返回删除行数，-1 表示重建失败
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_pruneLearning<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jlong {
    unowned_env
        .with_env(|_env| -> JniResult<jlong> { Ok(engine::prune_learning_store()) })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setNeuralRerankEnabled(enabled: Boolean) -> Boolean：开关本地神经整句重排（重建会话）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setNeuralRerankEnabled<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    enabled: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            let ok = engine::set_neural_rerank_enabled(enabled != JNI_FALSE);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// shutdown()：补充接口，释放引擎资源（写完学习日志、停掉后台写线程）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_shutdown<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::shutdown();
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// trimMemory()：内存压力回调，释放纯查询缓存（词库页/整句/联想/模糊/句模型续算），
/// 不改变当前组字与学习数据。必须在拥有引擎的线程调用。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_trimMemory<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::trim_memory_caches();
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// diagnosticStats() -> Array<String>：返回纯计数诊断快照（缓存命中/丢弃、阶段耗时），
/// 不含任何输入内容；必须在拥有引擎的线程调用（只读取原子计数与 thread_local 统计）。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_diagnosticStats<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let lines = engine::diagnostic_lines();
            let arr = env.with_local_frame_returning_local::<_, JObjectArray<JString>, jni::errors::Error>(
                lines.len() + 4,
                |env| {
                    let initial = JString::from_str(env, "")?;
                    let arr = JObjectArray::<JString>::new(env, lines.len(), &initial)?;
                    for (i, line) in lines.iter().enumerate() {
                        let element = JString::from_str(env, line)?;
                        arr.set_element(env, i, &element)?;
                    }
                    Ok(arr)
                },
            )?;
            Ok(arr.as_raw() as jobjectArray)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// v0.9.219 候选传输协议：来源标签只在 Rust 策略层消费，不再跨 JNI 传输；
/// 第 4 槽改为组字态错音/错字提示（无则空串），由引擎线程计算，主线程不再调用 JNI cuoyinHint。
/// 打包格式：[composing("1"/"0"), preedit, prediction("1"/"0"), hint, 候选...]
fn snapshot_hint(snap: &engine::UiSnapshot) -> &'static str {
    if !snap.composing {
        return "";
    }
    match snap.candidates.first() {
        Some(word) => cuoyin::hint_for(&snap.preedit, word),
        None => "",
    }
}

fn snapshot_to_array(env: &mut Env, snap: &engine::UiSnapshot) -> JniResult<jobjectArray> {
    // 直接把字段写入 JNI 数组，不再先建 items Vec 再二次搬运 String
    let total = 4 + snap.candidates.len();
    let hint = snapshot_hint(snap);
    let arr = env.with_local_frame_returning_local::<_, JObjectArray<JString>, jni::errors::Error>(total + 4, |env| {
        let initial = JString::from_str(env, "")?;
        let arr = JObjectArray::<JString>::new(env, total, &initial)?;
        let composing = if snap.composing { "1" } else { "0" };
        let prediction = if snap.prediction { "1" } else { "0" };
        let e0 = JString::from_str(env, composing)?;
        let e1 = JString::from_str(env, &snap.preedit)?;
        let e2 = JString::from_str(env, prediction)?;
        let e3 = JString::from_str(env, hint)?;
        arr.set_element(env, 0, &e0)?;
        arr.set_element(env, 1, &e1)?;
        arr.set_element(env, 2, &e2)?;
        arr.set_element(env, 3, &e3)?;
        for (i, word) in snap.candidates.iter().enumerate() {
            let element = JString::from_str(env, word)?;
            arr.set_element(env, 4 + i, &element)?;
        }
        Ok::<_, jni::errors::Error>(arr)
    })?;
    Ok(arr.as_raw() as jobjectArray)
}

fn select_result_to_array(env: &mut Env, text: &str, snap: &engine::UiSnapshot) -> JniResult<jobjectArray> {
    let total = 5 + snap.candidates.len();
    let hint = snapshot_hint(snap);
    let arr = env.with_local_frame_returning_local::<_, JObjectArray<JString>, jni::errors::Error>(total + 4, |env| {
        let initial = JString::from_str(env, "")?;
        let arr = JObjectArray::<JString>::new(env, total, &initial)?;
        let composing = if snap.composing { "1" } else { "0" };
        let prediction = if snap.prediction { "1" } else { "0" };
        let e0 = JString::from_str(env, text)?;
        let e1 = JString::from_str(env, composing)?;
        let e2 = JString::from_str(env, &snap.preedit)?;
        let e3 = JString::from_str(env, prediction)?;
        let e4 = JString::from_str(env, hint)?;
        arr.set_element(env, 0, &e0)?;
        arr.set_element(env, 1, &e1)?;
        arr.set_element(env, 2, &e2)?;
        arr.set_element(env, 3, &e3)?;
        arr.set_element(env, 4, &e4)?;
        for (i, word) in snap.candidates.iter().enumerate() {
            let element = JString::from_str(env, word)?;
            arr.set_element(env, 5 + i, &element)?;
        }
        Ok::<_, jni::errors::Error>(arr)
    })?;
    Ok(arr.as_raw() as jobjectArray)
}

/// selectSnapshot(index: Int) -> Array<String>：选中候选并一次取回 [上屏文本, composing, preedit, prediction, hint, 候选...]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_selectSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    index: jint,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            if index < 0 {
                engine::snapshot_with(|snap| select_result_to_array(env, "", snap))
            } else {
                engine::select_snapshot_with(index as usize, |text, snap| {
                    select_result_to_array(env, text, snap)
                })
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// pushKeySnapshot(key: String) -> Array<String>：推入按键并一次取回完整展示快照
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_pushKeySnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    key: JString<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let k = key.try_to_string(env)?;
            engine::push_key_snapshot_with(&k, |snap| snapshot_to_array(env, snap))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// snapshot() -> Array<String>：只读当前展示快照
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_snapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            engine::snapshot_with(|snap| snapshot_to_array(env, snap))
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}


/// probeAutoCorrection(modelHint) -> Array<String>：Rust 侧生成纠错变体并探测。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_probeAutoCorrection<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    model_hint: JString<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let hint = model_hint.try_to_string(env)?;
            let result = engine::probe_auto_correction(&hint);
            to_string_array(env, &result)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// pollRescoring() -> Int：整句重排空闲轮询（0=继续，1=已更新，-1=空闲/超时停止）。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_pollRescoring<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jint {
    unowned_env
        .with_env(|_env| -> JniResult<jint> {
            Ok(engine::poll_rescoring())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// noteBackspace()：通知引擎输入框里刚上屏的文字被退格删掉一个字符（无组字时）。
/// 供「退格删光重打换词」撤销上次学习使用；线程内排队由 Kotlin enginePost 保证 FIFO。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_noteBackspace<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            engine::note_backspace();
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// resetLearning() -> Boolean：清空学习数据并重建会话
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_resetLearning<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            Ok(if engine::reset_learning() {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}


/// setRescoringContext(context: String)：把最近上屏的文字作为整句联想/神经重排的上下文
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_setRescoringContext<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    context: JString<'local>,
) {
    unowned_env
        .with_env(|env| -> JniResult<()> {
            let c = context.try_to_string(env)?;
            engine::set_rescoring_context(&c);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}


/// schemeReset(session)：输入框切换/语言切换/完成输入时清空输入方案状态机全部状态并绑定会话。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_schemeReset<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session: jlong,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            scheme::reset_global(session);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// schemeExternalCommit()：宿主完成一次外部上屏（候选/剪贴板/动作键）后清掉临时方案状态。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_schemeExternalCommit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            scheme::external_commit_global();
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// schemeCursorMoved(session)：光标/选区真实移动时清空空格转换/重复标点/成对栈（仅当前会话）。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_schemeCursorMoved<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    session: jlong,
) {
    unowned_env
        .with_env(|_env| -> JniResult<()> {
            scheme::cursor_moved_global(session);
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>();
}

/// schemeKey(key, flags, before, after, nowMs, session) -> Array<String>
/// 输入方案状态机（全拼键路由/标点/空格转换/成对/重复/双击空格），返回宿主需顺序执行的命令。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_milanime_NativeBridge_schemeKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    key: JString<'local>,
    flags: jint,
    before: JString<'local>,
    after: JString<'local>,
    now_ms: jlong,
    session: jlong,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let k = key.try_to_string(env)?;
            let b = before.try_to_string(env)?;
            let a = after.try_to_string(env)?;
            let cmds = scheme::key_global(&k, flags as u32, &b, &a, now_ms, session);
            to_string_array(env, &cmds)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}
