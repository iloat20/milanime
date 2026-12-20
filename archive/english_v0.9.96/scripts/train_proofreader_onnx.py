#!/usr/bin/env python3
"""训练并导出米兰键盘（milaniem）端侧英文拼写神经校对模型（纯本地、无外部语料）。
数据来源：项目自带 assets/dict/msime-english.db 的词频表，构造键盘邻键/漏打/多打/颠倒错拼样本，
训练 10→16→1 MLP，导出为 assets/models/english_proofreader.onnx。
"""
import sqlite3, random, math, os
import numpy as np
import onnx
from onnx import helper, TensorProto, numpy_helper

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DB = os.path.join(ROOT, "app/src/main/assets/dict/msime-english.db")
OUT = os.path.join(ROOT, "app/src/main/assets/models/english_proofreader.onnx")
rng = random.Random(20261217)
np.random.seed(20261217)

ROWS = "qwertyuiopasdfghjklzxcvbnm"
POS = {c: (i // 10, i % 10) for i, c in enumerate(ROWS)}
ADJ = {}
for c, (r, col) in POS.items():
    ADJ[c] = {d for d, (r2, c2) in POS.items() if abs(r - r2) <= 1 and abs(col - c2) <= 1 and d != c}

def key_near(a, b):
    if a == b: return True
    if a not in POS or b not in POS: return False
    r1, c1 = POS[a]; r2, c2 = POS[b]
    return abs(r1 - r2) <= 1 and abs(c1 - c2) <= 1

def edit_dist(a, b):
    # 与 Kotlin EnglishDistance.bounded 一致：Damerau-Levenshtein，相邻换位按 1 次编辑计
    n, m = len(a), len(b)
    prev2 = [0] * (m + 1)
    prev1 = list(range(m + 1))
    for i in range(1, n + 1):
        cur = [0] * (m + 1)
        cur[0] = i
        for j in range(1, m + 1):
            cost = 0 if a[i - 1] == b[j - 1] else 1
            v = min(prev1[j] + 1, cur[j - 1] + 1, prev1[j - 1] + cost)
            if i > 1 and j > 1 and a[i - 1] == b[j - 2] and a[i - 2] == b[j - 1]:
                v = min(v, prev2[j - 2] + 1)
            cur[j] = v
        prev2, prev1 = prev1, cur
    return prev1[m]

def feats(q, c, weight, maxw):
    # 与 Kotlin NeuralProofreader.features 严格一致
    n, m = len(q), len(c)
    mx = max(n, m, 1)
    dist = edit_dist(q, c)
    trans = sum(1 for i in range(min(n, m) - 1) if q[i] == c[i + 1] and q[i + 1] == c[i])
    from collections import Counter
    a, b = Counter(q), Counter(c)
    overlap = sum(min(a[k], b[k]) for k in a)
    cp = 0
    while cp < n and cp < m and q[cp] == c[cp]: cp += 1
    sp = 0
    while sp < n and sp < m and q[n - 1 - sp] == c[m - 1 - sp]: sp += 1
    aligned = min(n, m)
    near = sum(1 for i in range(aligned) if key_near(q[i], c[i]))
    return [
        dist / mx,
        1.0 if q[0] == c[0] else 0.0,
        1.0 if q[-1] == c[-1] else 0.0,
        abs(n - m) / mx,
        trans / mx,
        overlap / mx,
        cp / mx,
        sp / mx,
        math.log1p(weight) / math.log1p(maxw),
        near / max(aligned, 1),
    ]

db = sqlite3.connect(DB)
words = [(w.lower(), disp, wt) for w, disp, wt in db.execute(
    "SELECT word, display, weight FROM english_words WHERE length(word) BETWEEN 3 AND 14 ORDER BY weight DESC LIMIT 6000")]
valid = {w for w, _, _ in words}
maxw = max(wt for _, _, wt in words)

def make_typo(w):
    # 组合键盘邻键替换、漏打、多打、相邻颠倒；约 1~2 处
    s = list(w)
    for _ in range(1 if rng.random() < 0.75 else 2):
        if not s: break
        op = rng.random()
        i = rng.randrange(len(s))
        if op < 0.35 and len(s) > 1 and i < len(s) - 1:
            s[i], s[i + 1] = s[i + 1], s[i]
        elif op < 0.60 and len(s) > 3:
            s.pop(i)
        elif op < 0.82:
            ch = s[i]
            if ch in ADJ and ADJ[ch]:
                s[i] = rng.choice(sorted(ADJ[ch]))
        else:
            ch = s[i]
            if ch in ADJ and ADJ[ch]:
                s.insert(i, rng.choice(sorted(ADJ[ch])))
    return "".join(s)

X, y = [], []
by_len = {}
for w, _, wt in words:
    by_len.setdefault(len(w), []).append(w)
for w, _, wt in words:
    for _ in range(2):
        q = make_typo(w)
        if q == w or q in valid:
            continue
        X.append(feats(q, w, wt, maxw)); y.append(1.0)
        # 负样本：同长度/接近长度且编辑距离<=2 的其他词
        pool = by_len.get(len(w), []) + by_len.get(len(w) - 1, []) + by_len.get(len(w) + 1, [])
        cand = rng.sample(pool, min(20, len(pool)))
        added = 0
        for cw in cand:
            if cw == w or cw == q: continue
            if edit_dist(q, cw) <= 2:
                X.append(feats(q, cw, dict((a, wt2) for a, _, wt2 in words).get(cw, 1), maxw)); y.append(0.0)
                added += 1
                if added >= 2: break

X = np.array(X, dtype=np.float32); y = np.array(y, dtype=np.float32)
print("samples", X.shape, "pos", int(y.sum()))
# 2 层 MLP 10->16(tanh)->1(sigmoid)，SGD + momentum
W1 = (np.random.randn(10, 16) * 0.25).astype(np.float32); b1 = np.zeros(16, dtype=np.float32)
W2 = (np.random.randn(16, 1) * 0.25).astype(np.float32); b2 = np.zeros(1, dtype=np.float32)
params = [W1, b1, W2, b2]; m = [np.zeros_like(p) for p in params]
lr = 0.03
for epoch in range(40):
    idx = np.random.permutation(len(X))
    for start in range(0, len(X), 256):
        bi = idx[start:start + 256]
        xb, yb = X[bi], y[bi][:, None]
        h = np.tanh(xb @ W1 + b1)
        z = h @ W2 + b2
        p = 1 / (1 + np.exp(-z))
        dz = (p - yb) / len(bi)
        grads = []
        gW2 = h.T @ dz; gb2 = dz.sum(0)
        dh = (dz @ W2.T) * (1 - h * h)
        gW1 = xb.T @ dh; gb1 = dh.sum(0)
        for k, (g, mm) in enumerate(zip([gW1, gb1, gW2, gb2], m)):
            mm *= 0.9; mm += g
            params[k] -= lr * mm
    if epoch % 10 == 9:
        h = np.tanh(X @ W1 + b1); p = 1 / (1 + np.exp(-(h @ W2 + b2)))
        acc = ((p[:, 0] > 0.5) == y).mean()
        print("epoch", epoch + 1, "acc", round(float(acc), 4))

# 导出单输入单输出 ONNX（opset 17）：tanh(X@W1+b1)@W2+b2 -> sigmoid
inp = helper.make_tensor_value_info("features", TensorProto.FLOAT, [1, 10])
out = helper.make_tensor_value_info("score", TensorProto.FLOAT, [1, 1])
inits = [numpy_helper.from_array(W1.copy(), "W1t"), numpy_helper.from_array(b1, "b1"),
         numpy_helper.from_array(W2.copy(), "W2t"), numpy_helper.from_array(b2, "b2")]
nodes = [
    helper.make_node("MatMul", ["features", "W1t"], ["h0"]),
    helper.make_node("Add", ["h0", "b1"], ["h1"]),
    helper.make_node("Tanh", ["h1"], ["h2"]),
    helper.make_node("MatMul", ["h2", "W2t"], ["h3"]),
    helper.make_node("Add", ["h3", "b2"], ["logit"]),
    helper.make_node("Sigmoid", ["logit"], ["score"]),
]
graph = helper.make_graph(nodes, "english_proofreader_mlp", [inp], [out], initializer=inits)
model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
model.ir_version = 8
onnx.checker.check_model(model)
os.makedirs(os.path.dirname(OUT), exist_ok=True)
onnx.save(model, OUT)
print("saved", OUT, os.path.getsize(OUT), "bytes")
