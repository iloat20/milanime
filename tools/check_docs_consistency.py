#!/usr/bin/env python3
"""文档/代码单一真源一致性门禁（v0.9.253）：版本号、词典版本、已过期架构表述。"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def main() -> int:
    errors: list[str] = []
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    m_ver = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)
    m_code = re.search(r"versionCode\s*=\s*(\d+)", gradle)
    dict_ver = (ROOT / "tools/lexicon/DICT_VERSION").read_text(encoding="utf-8").strip()
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    if not m_ver or f"v{m_ver.group(1)}" not in readme:
        errors.append("README 顶部版本未同步 app/build.gradle.kts versionName")
    if not m_code or f"versionCode {m_code.group(1)}" not in readme:
        errors.append("README 顶部 versionCode 未同步 app/build.gradle.kts")
    if f"当前 `DICT_VERSION` {dict_ver}" not in readme:
        errors.append(f"README 词典版本未同步 DICT_VERSION={dict_ver}")
    stale_phrases = [
        "v0.9.219 起主线程零 JNI",
        "主线程零 JNI、零同步词典查询",
        ":llm 进程/模型恢复",
        "ONNX Runtime 会话创建放到 initWorker",
        "24 个 `Java_com_milanime_NativeBridge_*` 导出",
        "无九键、无滑行",
        "无九键路径",
        "测试期仅 JUnit 4.13.2（",
    ]
    scan_files = [
        "README.md", "BENCHMARK.md", "PERF_BASELINE.md", "MEMORY_BACKGROUND_AUDIT.md",
        "OPTIMIZATION_LOG.md", "OFFLINE_ARCHITECTURE_AUDIT.md",
        "docs/DEVICE_MATRIX.md", "docs/ENGINE_VENDOR_PROVENANCE.md",
        "app/src/main/java/com/milanime/ImeService.kt",
    ]
    for rel in scan_files:
        text = (ROOT / rel).read_text(encoding="utf-8")
        for phrase in stale_phrases:
            if phrase in text:
                errors.append(f"{rel} 仍含过期表述: {phrase}")
    benchmark = (ROOT / "BENCHMARK.md").read_text(encoding="utf-8")
    m_dict = re.search(r"词典版本\s*([0-9][0-9.]*)", benchmark)
    if not m_dict or m_dict.group(1) != dict_ver:
        errors.append(f"BENCHMARK.md 词典版本未同步 DICT_VERSION={dict_ver}")
    strings = (ROOT / "app/src/main/res/values/strings.xml").read_text(encoding="utf-8")
    if "Qwen 搭配模型（MIT）" not in strings or "万象错音提示（CC BY 4.0）" not in strings:
        errors.append("strings.xml about_license 许可口径未更新")
    sbom = ROOT / "THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json"
    if not sbom.is_file():
        errors.append("缺少第三方 SBOM THIRD_PARTY_NOTICES/rust-cargo-lock-sbom.json")
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"文档事实一致: app v{m_ver.group(1)} (versionCode {m_code.group(1)}), DICT_VERSION {dict_ver}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
