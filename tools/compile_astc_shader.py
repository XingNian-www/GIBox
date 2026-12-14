#!/usr/bin/env python3
"""Compile app/src/main/cpp/vk_astc.comp -> app/src/main/cpp/vk_astc.inc (Vulkan 1.0 SPIR-V)."""
import pathlib, struct, subprocess, sys, tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/cpp/vk_astc.comp"
DST = ROOT / "app/src/main/cpp/vk_astc.inc"
SHADER_TOOLS = pathlib.Path("/opt/android-sdk/ndk/27.2.12479018/shader-tools/linux-x86_64")
GLSLC = SHADER_TOOLS / "glslc"
SPIRV_VAL = SHADER_TOOLS / "spirv-val"

with tempfile.TemporaryDirectory() as td:
    spv = pathlib.Path(td) / "vk_astc.spv"
    subprocess.run([str(GLSLC), "--target-env=vulkan1.0", "-O", "-fshader-stage=compute", str(SRC), "-o", str(spv)], check=True)
    subprocess.run([str(SPIRV_VAL), "--target-env", "vulkan1.0", str(spv)], check=True)
    data = spv.read_bytes()
    assert len(data) % 4 == 0
    words = struct.unpack(f"<{len(data)//4}I", data)

lines = ["// Generated from vk_astc.comp by tools/compile_astc_shader.py"]
for i in range(0, len(words), 8):
    chunk = words[i:i+8]
    lines.append(",".join(f"0x{w:08x}" for w in chunk) + ",")
DST.write_text("\n".join(lines) + "\n", encoding="utf-8")
print(f"Compiled {SRC.name} -> {DST.name} ({len(words)} SPIR-V words, {len(data)} bytes)")
