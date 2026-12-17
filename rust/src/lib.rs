//! MiniIME 的 Rust 侧：JNI 导出层。
//!
//! 所有 JNI 函数都只做“类型转换 + 转发”，真正的逻辑在 engine.rs（msime-engine 适配层）。
//! 边界约定：只传 UTF-8 字符串和字符串数组（Java String / String[]），不传复杂对象。
//!
//! 导出的 5 个最小接口：init / pushKey / select / reset / isComposing。
//! 另有补充接口（仍只用字符串/字符串数组/布尔/整数，不破坏边界约定）：
//! - shutdown：对应 msime_engine::shutdown()，在 ImeService.onDestroy 时调用；
//! - candidates / preedit：阶段 6 新增的只读快照接口，用于 select 后刷新候选栏与显示正在输入的拼音。

pub mod engine;

use jni::errors::{Result as JniResult, ThrowRuntimeExAndDefault};
use jni::objects::{JClass, JObjectArray, JString};
use jni::refs::Reference;
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jobjectArray, jstring};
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
pub extern "system" fn Java_com_example_miniime_NativeBridge_init<'local>(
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

/// pushKey(key: String) -> Array<String>
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_pushKey<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    key: JString<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let k = key.try_to_string(env)?;
            let candidates = engine::push_key(&k);
            to_string_array(env, &candidates)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// select(index: Int) -> String
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_select<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    index: jint,
) -> jstring {
    unowned_env
        .with_env(|env| -> JniResult<jstring> {
            // 负数或越界索引由上层拦下，返回空串
            let text = if index < 0 {
                String::new()
            } else {
                engine::select(index as usize)
            };
            let result = JString::from_str(env, text)?;
            Ok(result.as_raw() as jstring)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// reset()
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_reset<'local>(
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

/// isComposing() -> Boolean
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_isComposing<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            Ok(if engine::is_composing() {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// candidates()：阶段 6 补充接口，只读当前候选快照（不改变状态），供 select 后刷新候选栏
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_candidates<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let candidates = engine::candidates();
            to_string_array(env, &candidates)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// preedit()：阶段 6 补充接口，返回当前组字的拼音串（UTF-8 字符串），无组字时为空串
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_preedit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jstring {
    unowned_env
        .with_env(|env| -> JniResult<jstring> {
            let text = engine::preedit();
            let result = JString::from_str(env, text)?;
            Ok(result.as_raw() as jstring)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// isPrediction() -> Boolean：当前是否处于联想（下一词预测）态
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_isPrediction<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jboolean {
    unowned_env
        .with_env(|_env| -> JniResult<jboolean> {
            Ok(if engine::is_prediction() {
                JNI_TRUE
            } else {
                JNI_FALSE
            })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// setPredictionAllowed(allowed: Boolean)：临时开关联想（英文模式关闭）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_setPredictionAllowed<'local>(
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

/// setLearningEnabled(enabled: Boolean) -> Boolean：临时开关学习（敏感输入框关闭，普通输入框恢复）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_setLearningEnabled<'local>(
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

/// shutdown()：补充接口，释放引擎资源（写完学习日志、停掉后台写线程）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_shutdown<'local>(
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

/// 把 UiSnapshot 打包成 String[]：[composing("1"/"0"), preedit, prediction("1"/"0"), 候选...]
fn snapshot_to_array(env: &mut Env, snap: engine::UiSnapshot) -> JniResult<jobjectArray> {
    let mut items = Vec::with_capacity(3 + snap.candidates.len());
    items.push(if snap.composing { "1".to_owned() } else { "0".to_owned() });
    items.push(snap.preedit);
    items.push(if snap.prediction { "1".to_owned() } else { "0".to_owned() });
    items.extend(snap.candidates);
    to_string_array(env, &items)
}

/// selectSnapshot(index: Int) -> Array<String>：选中候选并一次取回 [上屏文本, composing, preedit, prediction, 候选...]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_selectSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    index: jint,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let (text, snap) = if index < 0 {
                (String::new(), engine::snapshot())
            } else {
                engine::select_snapshot(index as usize)
            };
            let mut items = Vec::with_capacity(4 + snap.candidates.len());
            items.push(text);
            items.push(if snap.composing { "1".to_owned() } else { "0".to_owned() });
            items.push(snap.preedit);
            items.push(if snap.prediction { "1".to_owned() } else { "0".to_owned() });
            items.extend(snap.candidates);
            to_string_array(env, &items)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// removeCandidateSnapshot(index: Int) -> Array<String>：删除个人词库候选并取回 [handled, composing, preedit, prediction, 候选...]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_removeCandidateSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    index: jint,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let (handled, snap) = if index < 0 {
                (false, engine::snapshot())
            } else {
                engine::remove_candidate_snapshot(index as usize)
            };
            let mut items = Vec::with_capacity(4 + snap.candidates.len());
            items.push(if handled { "1".to_owned() } else { "0".to_owned() });
            items.push(if snap.composing { "1".to_owned() } else { "0".to_owned() });
            items.push(snap.preedit);
            items.push(if snap.prediction { "1".to_owned() } else { "0".to_owned() });
            items.extend(snap.candidates);
            to_string_array(env, &items)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// pushKeySnapshot(key: String) -> Array<String>：推入按键并一次取回完整展示快照
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_pushKeySnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    key: JString<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let k = key.try_to_string(env)?;
            let snap = engine::push_key_snapshot(&k);
            snapshot_to_array(env, snap)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// snapshot() -> Array<String>：只读当前展示快照
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_snapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> jobjectArray {
    unowned_env
        .with_env(|env| -> JniResult<jobjectArray> {
            let snap = engine::snapshot();
            snapshot_to_array(env, snap)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}


/// setUserPhrases(keys: Array<String>, texts: Array<String>) -> Boolean：写入个人词库（编码 → 词语/短语）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_setUserPhrases<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    keys: JObjectArray<'local, JString<'local>>,
    texts: JObjectArray<'local, JString<'local>>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> JniResult<jboolean> {
            let mut k = Vec::new();
            let mut t = Vec::new();
            let count = keys.len(env)?;
            let tcount = texts.len(env)?;
            for i in 0..count.min(tcount) {
                let ks: JString = keys.get_element(env, i)?;
                let ts: JString = texts.get_element(env, i)?;
                k.push(ks.try_to_string(env)?);
                t.push(ts.try_to_string(env)?);
            }
            let ok = engine::set_user_phrases(&k, &t);
            Ok(if ok { JNI_TRUE } else { JNI_FALSE })
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// resetLearning() -> Boolean：清空学习数据并重建会话
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_example_miniime_NativeBridge_resetLearning<'local>(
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
pub extern "system" fn Java_com_example_miniime_NativeBridge_setRescoringContext<'local>(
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
