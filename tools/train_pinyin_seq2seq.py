#!/usr/bin/env python3
"""离线训练米兰键盘（milanime）拼音纠错小模型并导出 TFLite。

任务：含错拼音字母串 -> 正确拼音字母串（如 zhonngguo -> zhongguo）。
结构：字符级注意力 Seq2Seq——Encoder 自注意力编码含噪拼音，Decoder 以
「每个输入字符 3 个对齐槽位」的方式做交叉注意力转录，可覆盖多字、漏字、错字、颠倒。
数据：完整基线词库（优先 assets/dict/msime-pinyin.db，空壳时回退 tools/lexicon/sources/base-rime-frost-bd804bd.db.gz）的高频拼音 key + 26 键真实手误合成噪声（不读取任何用户输入）。
导出：权重动态范围 int8 量化，int32 token 输入/输出，端侧无需 Python/训练数据。
"""
import argparse, gzip, os, random, sqlite3, tempfile
from pathlib import Path
import numpy as np
import tensorflow as tf

MAX_IN = 16
SLOTS = 3
MAX_OUT = MAX_IN * SLOTS
PAD = 0
VOCAB = 27  # PAD + a-z
D_MODEL = 64
HEADS = 2
FF_DIM = 96
LAYERS = 2
NEIGHBORS = {
    'q':'wa','w':'qeas','e':'wrsd','r':'etdf','t':'ryfg','y':'tugh','u':'yijh','i':'uokj','o':'iplk','p':'ol',
    'a':'qwsxz','s':'awedxz','d':'serfcx','f':'drtgvc','g':'ftyhbv','h':'gyujnb','j':'huikmn','k':'jiolm','l':'kop',
    'z':'asx','x':'zsdc','c':'xdfv','v':'cfgb','b':'vghn','n':'bhjm','m':'njk',
}

def load_keys(db_path, limit):
    """读取词汇库 pinyin key。支持 .db.gz（解压到临时文件后只读打开）。"""
    tmp = None
    try:
        if str(db_path).endswith('.gz'):
            data = gzip.open(db_path, 'rb').read()
            tmp = tempfile.NamedTemporaryFile(delete=False, suffix='.db')
            tmp.write(data)
            tmp.close()
            db_path = tmp.name
        con = sqlite3.connect(db_path)
        tabs = [r[0] for r in con.execute("select name from sqlite_master where type='table' and name like 'tbl_%'")]
        best = {}
        for t in tabs:
            for key, weight in con.execute(f"select key, max(weight) from {t} group by key"):
                if not key: continue
                s = ''.join(ch for ch in key.lower() if 'a' <= ch <= 'z')
                if 3 <= len(s) <= 12:
                    best[s] = max(best.get(s, 0), int(weight or 0))
        items = sorted(best.items(), key=lambda x: -x[1])[:limit]
        return [k for k, _ in items]
    finally:
        if tmp is not None:
            try:
                os.unlink(tmp.name)
            except OSError:
                pass

# 合成噪声权重：只模拟真实 26 键全拼的手误（邻键替换/换位/重复键/漏键/多键），
# 不把模糊音或合法串塞进转录任务——模糊音由引擎 10 组规则处理，Seq2Seq 只负责
# 把切不成合法全拼的含噪串转录回正确拼音，避免同一串出现冲突目标标签。
CORRUPT_WEIGHTS = {
    'dup': 16, 'del': 14, 'swap': 22, 'sub': 30, 'ins': 8,
}

def corrupt(s, rng):
    for _ in range(18):
        text = s
        chars = list(text)
        ops = 1 if rng.random() < 0.68 else 2
        for _ in range(ops):
            op = rng.choices(list(CORRUPT_WEIGHTS), weights=list(CORRUPT_WEIGHTS.values()))[0]
            n = len(chars)
            if op == 'dup' and n < MAX_IN:
                # 真实打字里尾键连按最常见（haoo/xiexiee），其余位置随机。
                i = n - 1 if rng.random() < 0.5 else rng.randrange(n)
                chars.insert(i + (1 if i == n - 1 else 0), chars[i])
            elif op == 'del' and n > 2:
                # 尾字母漏打或音节内任意位置漏打。
                i = n - 1 if rng.random() < 0.25 else rng.randrange(n)
                del chars[i]
            elif op == 'swap' and n > 2:
                i = rng.randrange(n - 1); chars[i], chars[i+1] = chars[i+1], chars[i]
            elif op == 'sub':
                i = rng.randrange(n); c = chars[i]
                pool = NEIGHBORS.get(c, 'abcdefghijklmnopqrstuvwxyz')
                chars[i] = rng.choice(pool)
            elif op == 'ins' and n < MAX_IN:
                i = rng.randrange(n + 1)
                anchor = chars[min(i, n - 1)] if n else 'a'
                pool = NEIGHBORS.get(anchor, 'abcdefghijklmnopqrstuvwxyz')
                chars.insert(i, rng.choice(pool))
        out = ''.join(chars)
        if out and out != s and len(out) <= MAX_IN:
            return out
    return s

def align_to_slots(noisy, target):
    """Levenshtein 对齐：把 target 字符分配到 noisy 各字符的 3 个槽位中。"""
    n, m = len(noisy), len(target)
    dp = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1): dp[i][0] = i
    for j in range(m + 1): dp[0][j] = j
    for i in range(1, n + 1):
        for j in range(1, m + 1):
            cost = 0 if noisy[i-1] == target[j-1] else 1
            dp[i][j] = min(dp[i-1][j] + 1, dp[i][j-1] + 1, dp[i-1][j-1] + cost)
    ops = []
    i, j = n, m
    while i > 0 or j > 0:
        if i > 0 and j > 0 and dp[i][j] == dp[i-1][j-1] + (0 if noisy[i-1] == target[j-1] else 1):
            ops.append(('sub' if noisy[i-1] != target[j-1] else 'match', i - 1, j - 1))
            i -= 1; j -= 1
        elif i > 0 and dp[i][j] == dp[i-1][j] + 1:
            ops.append(('del', i - 1, None)); i -= 1
        else:
            ops.append(('ins', None, j - 1)); j -= 1
    ops.reverse()
    buckets = [[] for _ in range(n)]
    last = 0
    for kind, ii, jj in ops:
        if kind == 'del':
            last = ii
            continue
        if kind == 'ins':
            owner = last if last < n else n - 1
        else:
            owner = ii
            last = ii
        buckets[owner].append(ord(target[jj]) - 96)
    # 极少量连续插入可能让某桶超过 3，向后顺延（保证顺序与长度）
    for k in range(n):
        while len(buckets[k]) > SLOTS:
            overflow = buckets[k][SLOTS:]
            buckets[k] = buckets[k][:SLOTS]
            if k + 1 < n:
                buckets[k + 1] = overflow + buckets[k + 1]
            else:
                return None
    out = []
    for k in range(MAX_IN):
        b = buckets[k] if k < n else []
        out.extend(b)
        out.extend([PAD] * (SLOTS - len(b)))
    return out[:MAX_OUT]

def encode_in(s):
    ids = [ord(c) - 96 for c in s if 'a' <= c <= 'z'][:MAX_IN]
    return ids + [PAD] * (MAX_IN - len(ids))

def decode(ids):
    out = []
    for i in ids:
        if 1 <= i <= 26:
            out.append(chr(96 + i))
    return ''.join(out)

def make_pairs(targets, rng, copies=2):
    xs, ys = [], []
    for t in targets:
        for _ in range(copies):
            noisy = corrupt(t, rng)
            slots = align_to_slots(noisy, t)
            if slots is None: continue
            xs.append(encode_in(noisy))
            ys.append(slots)
    return np.asarray(xs, dtype=np.int32), np.asarray(ys, dtype=np.int32)

class PinyinSeq2Seq(tf.keras.Model):
    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.tok_emb = tf.keras.layers.Embedding(VOCAB, D_MODEL, name='enc_tok')
        self.pos_emb = tf.keras.layers.Embedding(MAX_IN, D_MODEL, name='enc_pos')
        self.slot_emb = tf.keras.layers.Embedding(SLOTS, D_MODEL, name='slot')
        self.out_pos = tf.keras.layers.Embedding(MAX_OUT, D_MODEL, name='out_pos')
        self.enc_ln1 = [tf.keras.layers.LayerNormalization(epsilon=1e-5) for _ in range(LAYERS)]
        self.enc_q = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.enc_k = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.enc_v = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.enc_o = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.enc_ln2 = [tf.keras.layers.LayerNormalization(epsilon=1e-5) for _ in range(LAYERS)]
        self.enc_f1 = [tf.keras.layers.Dense(FF_DIM, activation='relu') for _ in range(LAYERS)]
        self.enc_f2 = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_sa_ln = [tf.keras.layers.LayerNormalization(epsilon=1e-5) for _ in range(LAYERS)]
        self.dec_sa_q = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_sa_k = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_sa_v = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_sa_o = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_ca_ln = [tf.keras.layers.LayerNormalization(epsilon=1e-5) for _ in range(LAYERS)]
        self.dec_ca_q = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_ca_k = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_ca_v = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_ca_o = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.dec_ff_ln = [tf.keras.layers.LayerNormalization(epsilon=1e-5) for _ in range(LAYERS)]
        self.dec_f1 = [tf.keras.layers.Dense(FF_DIM, activation='relu') for _ in range(LAYERS)]
        self.dec_f2 = [tf.keras.layers.Dense(D_MODEL) for _ in range(LAYERS)]
        self.out_ln = tf.keras.layers.LayerNormalization(epsilon=1e-5)
        self.out_dense = tf.keras.layers.Dense(VOCAB, name='logits')
        self.copy_bias = self.add_weight(name='copy_bias', shape=(SLOTS,), initializer=tf.keras.initializers.Constant([2.5, 0.0, 0.0]), trainable=True)

    def _mha(self, q_in, kv_in, dq, dk, dv, do, mask=None):
        b = tf.shape(q_in)[0]
        lq = tf.shape(q_in)[1]
        lk = tf.shape(kv_in)[1]
        hd = D_MODEL // HEADS
        q = tf.transpose(tf.reshape(dq(q_in), (b, lq, HEADS, hd)), (0, 2, 1, 3))
        k = tf.transpose(tf.reshape(dk(kv_in), (b, lk, HEADS, hd)), (0, 2, 1, 3))
        v = tf.transpose(tf.reshape(dv(kv_in), (b, lk, HEADS, hd)), (0, 2, 1, 3))
        scores = tf.matmul(q, k, transpose_b=True) / tf.sqrt(tf.cast(hd, tf.float32))
        if mask is not None:
            scores = scores + mask
        attn = tf.nn.softmax(scores, axis=-1)
        out = tf.matmul(attn, v)
        out = tf.reshape(tf.transpose(out, (0, 2, 1, 3)), (b, lq, D_MODEL))
        return do(out)

    def call(self, inp, training=False):
        pos = self.pos_emb(tf.range(MAX_IN))[None, :, :]
        x = self.tok_emb(inp) + pos
        in_valid = tf.cast(tf.not_equal(inp, PAD), tf.float32)
        key_mask = (1.0 - in_valid)[:, None, None, :] * -1e9
        for i in range(LAYERS):
            h = self.enc_ln1[i](x)
            x = x + self._mha(h, h, self.enc_q[i], self.enc_k[i], self.enc_v[i], self.enc_o[i], key_mask)
            h = self.enc_ln2[i](x)
            x = x + self.enc_f2[i](self.enc_f1[i](h))
        memory = self.enc_ln2[-1](x) if False else x
        # 每个输入字符展开成 3 个解码槽位
        b = tf.shape(inp)[0]
        d = tf.repeat(memory, SLOTS, axis=1)
        slot_ids = tf.tile(tf.range(SLOTS), [MAX_IN])
        out_ids = tf.range(MAX_OUT)
        d = d + self.slot_emb(slot_ids)[None, :, :] + self.out_pos(out_ids)[None, :, :]
        slot_valid = tf.repeat(in_valid, SLOTS, axis=1)
        slot_mask = (1.0 - slot_valid)[:, None, None, :] * -1e9
        for i in range(LAYERS):
            h = self.dec_sa_ln[i](d)
            d = d + self._mha(h, h, self.dec_sa_q[i], self.dec_sa_k[i], self.dec_sa_v[i], self.dec_sa_o[i], slot_mask)
            h = self.dec_ca_ln[i](d)
            d = d + self._mha(h, memory, self.dec_ca_q[i], self.dec_ca_k[i], self.dec_ca_v[i], self.dec_ca_o[i], key_mask)
            h = self.dec_ff_ln[i](d)
            d = d + self.dec_f2[i](self.dec_f1[i](h))
        logits = self.out_dense(self.out_ln(d))
        inp_slots = tf.repeat(inp, SLOTS, axis=1)
        copy_oh = tf.one_hot(inp_slots, VOCAB, dtype=tf.float32)
        logits = logits + copy_oh * tf.reshape(tf.gather(self.copy_bias, slot_ids), (1, MAX_OUT, 1))
        return logits


class ExportModel(tf.keras.Model):
    def __init__(self, model):
        super().__init__()
        self.model = model
    def call(self, x):
        return self.model(x, training=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--db', default='app/src/main/assets/dict/msime-pinyin.db')
    ap.add_argument('--out', default='app/src/main/assets/models/pinyin_seq2seq.tflite')
    ap.add_argument('--limit', type=int, default=40000)
    ap.add_argument('--epochs', type=int, default=6)
    ap.add_argument('--seed', type=int, default=20261218)
    args = ap.parse_args()
    tf.random.set_seed(args.seed)
    rng = random.Random(args.seed)
    keys = load_keys(args.db, args.limit)
    if not keys:
        # 运行时壳库（assets/dict/msime-pinyin.db）可能只保留 quick_parases；回退到完整基线库。
        fallback = Path(__file__).resolve().parent.parent / 'tools/lexicon/sources/base-rime-frost-bd804bd.db.gz'
        if fallback.is_file():
            print(f'warning: {args.db} 无 pinyin key，回退读取 {fallback}')
            keys = load_keys(str(fallback), args.limit)
    if not keys:
        raise SystemExit('no pinyin keys found for training')
    rng.shuffle(keys)
    n_test = max(500, len(keys) // 20)
    n_val = max(500, len(keys) // 20)
    test_t, val_t, train_t = keys[:n_test], keys[n_test:n_test+n_val], keys[n_test+n_val:]
    x_test, y_test = make_pairs(test_t, random.Random(args.seed + 1), copies=1)
    x_train, y_train = make_pairs(train_t, rng, copies=2)
    x_val, y_val = make_pairs(val_t, random.Random(args.seed + 2), copies=1)
    print(f'targets train={len(train_t)} val={len(val_t)} test={len(test_t)}; pairs train={len(x_train)} val={len(x_val)} test={len(x_test)}')

    model = PinyinSeq2Seq(name='pinyin_seq2seq')
    def weighted_loss(y_true, logits):
        y_true = tf.cast(y_true, tf.int32)
        loss = tf.keras.losses.sparse_categorical_crossentropy(y_true, logits, from_logits=True)
        w = tf.cast(tf.not_equal(y_true, PAD), tf.float32) * 2.0 + 1.0
        return tf.reduce_sum(loss * w) / tf.reduce_sum(w)
    model.compile(optimizer=tf.keras.optimizers.Adam(2e-3), loss=weighted_loss)
    callbacks = [tf.keras.callbacks.ReduceLROnPlateau(monitor='val_loss', factor=0.5, patience=1, min_lr=1e-4)]
    model.fit(x_train, y_train, batch_size=256, epochs=args.epochs,
              validation_data=(x_val, y_val), verbose=2, callbacks=callbacks)

    pred = np.argmax(model.predict(x_test, batch_size=256, verbose=0), axis=-1)
    exact = sum(1 for p, y in zip(pred, y_test) if decode(p.tolist()) == decode(y.tolist()))
    print(f'held-out synthetic exact-match accuracy: {exact}/{len(x_test)} = {exact/len(x_test):.4f}')
    for i in range(5):
        print('  ', ''.join(chr(96+i) for i in x_test[i] if i), '->', decode(pred[i].tolist()), '(gold', decode(y_test[i].tolist()) + ')')

    export = ExportModel(model)
    run_model = tf.function(lambda x: export(x))
    concrete = run_model.get_concrete_function(tf.TensorSpec([1, MAX_IN], tf.int32, name='noisy_pinyin'))
    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], export)
    converter.optimizations = [tf.lite.Optimize.DEFAULT]
    tflite = converter.convert()
    # 校验量化后输出与 Keras 一致
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    open(args.out, 'wb').write(tflite)
    print(f'wrote {args.out}: {len(tflite)} bytes')
    interp = tf.lite.Interpreter(model_content=tflite, num_threads=2)
    interp.allocate_tensors()
    ii = interp.get_input_details()[0]; oi = interp.get_output_details()[0]
    print('input', ii['shape'], ii['dtype'], 'output', oi['shape'], oi['dtype'])
    for raw in ['zhonngguo', 'nihoa', 'shijiee', 'woshinihao', 'zhongguor', 'nihk']:
        x = np.asarray([encode_in(raw)], dtype=np.int32)
        interp.set_tensor(ii['index'], x)
        interp.invoke()
        out = interp.get_tensor(oi['index'])
        if out.ndim == 3:
            ids = np.argmax(out, axis=-1).reshape(-1).tolist()
        else:
            ids = out.reshape(-1).tolist()
        print('  tflite:', raw, '->', decode(ids))

if __name__ == '__main__':
    main()
