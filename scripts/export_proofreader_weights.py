#!/usr/bin/env python3
"""把 assets/models/english_proofreader.onnx 的 10→16→1 MLP 权重导出为纯 Kotlin 推理代码。

ONNX 模型保留为可复现来源资产；运行时不再需要 18 MB 的 ONNX Runtime。
用法：python3 scripts/export_proofreader_weights.py
"""
import os
import sys
import onnx
from onnx import numpy_helper

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODEL = os.path.join(ROOT, "app/src/main/assets/models/english_proofreader.onnx")
OUT = os.path.join(ROOT, "app/src/main/java/com/example/miniime/EnglishProofreaderModel.kt")


def fmt(x):
    # repr 保证 round-trip 精确到 float32 文本；Kotlin Float 字面量加 f 后缀
    s = f"{float(x):.9g}"
    if "e" not in s and "." not in s:
        s += ".0"
    return s + "f"


def main():
    m = onnx.load(MODEL)
    inits = {i.name: numpy_helper.to_array(i) for i in m.graph.initializer}
    for name in ("W1t", "b1", "W2t", "b2"):
        if name not in inits:
            sys.exit(f"missing initializer: {name}")
    W1 = inits["W1t"].astype("float32")
    b1 = inits["b1"].astype("float32")
    W2 = inits["W2t"].astype("float32").reshape(-1)
    b2 = inits["b2"].astype("float32").reshape(-1)
    assert W1.shape == (10, 16) and b1.shape == (16,) and W2.shape == (16,) and b2.shape == (1,)
    # 校验图确实是 MatMul->Add->Tanh->MatMul->Add->Sigmoid
    ops = [n.op_type for n in m.graph.node]
    if ops != ["MatMul", "Add", "Tanh", "MatMul", "Add", "Sigmoid"]:
        sys.exit(f"unexpected graph ops: {ops}")
    lines = []
    lines.append("package com.example.miniime")
    lines.append("")
    lines.append("import kotlin.math.exp")
    lines.append("import kotlin.math.tanh")
    lines.append("")
    lines.append("/**")
    lines.append(" * 由 scripts/export_proofreader_weights.py 从 assets/models/english_proofreader.onnx 自动生成，请勿手改。")
    lines.append(" * 模型结构：10 -> 16 (tanh) -> 1 (sigmoid)，纯 Kotlin 前向计算，零 native 依赖、零分配。")
    lines.append(" */")
    lines.append("object EnglishProofreaderModel {")
    lines.append("    const val INPUT_DIM = 10")
    lines.append("    const val HIDDEN_DIM = 16")
    lines.append("")
    lines.append("    private val W1 = floatArrayOf(")
    for i in range(10):
        row = ", ".join(fmt(v) for v in W1[i])
        lines.append(f"        {row},")
    lines.append("    )")
    lines.append("")
    lines.append("    private val B1 = floatArrayOf(")
    lines.append("        " + ", ".join(fmt(v) for v in b1) + ",")
    lines.append("    )")
    lines.append("")
    lines.append("    private val W2 = floatArrayOf(")
    lines.append("        " + ", ".join(fmt(v) for v in W2) + ",")
    lines.append("    )")
    lines.append("")
    lines.append(f"    private const val B2 = {fmt(b2[0])}")
    lines.append("")
    lines.append("    /** 返回 [0,1] 置信度；features 长度必须为 10。 */")
    lines.append("    fun score(features: FloatArray): Float {")
    lines.append("        var logit = B2.toDouble()")
    lines.append("        for (j in 0 until HIDDEN_DIM) {")
    lines.append("            var sum = B1[j].toDouble()")
    lines.append("            var k = j")
    lines.append("            for (i in 0 until INPUT_DIM) {")
    lines.append("                sum += features[i] * W1[k]")
    lines.append("                k += HIDDEN_DIM")
    lines.append("            }")
    lines.append("            logit += tanh(sum) * W2[j]")
    lines.append("        }")
    lines.append("        return (1.0 / (1.0 + exp(-logit))).toFloat()")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"wrote {OUT}")


if __name__ == "__main__":
    main()
