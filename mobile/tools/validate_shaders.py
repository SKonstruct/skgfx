#!/usr/bin/env python3
"""Compiles the GLSL ES 1.00 shaders embedded in mobile/skgfx.c with the reference compiler (glslangValidator).

The shaders are C string literals, some built from #define'd fragments; this expands them the way the C compiler would,
prepends `#version 100` (and the SAMPLES the occlusion shader expects) and validates each as a fragment or vertex shader.
Usage: validate_shaders.py [path/to/skgfx.c]. Needs glslangValidator on the PATH.
"""
import re
import subprocess
import sys
import tempfile
from pathlib import Path

source = Path(sys.argv[1] if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent / "skgfx.c").read_text()

# #define NAME "a" "b" \ "c" (continued lines) -> NAME: text
macros = {}
for m in re.finditer(r'^#define\s+(\w+)\s+((?:[^\n]*\\\n)*[^\n]*)$', source, re.M):
    body = m.group(2).replace("\\\n", " ")
    if '"' in body:
        macros[m.group(1)] = body

def literal(body):
    """The text of a run of string literals and macro names, joined."""
    out = []
    for token in re.finditer(r'"((?:[^"\\]|\\.)*)"|(\w+)', body):
        if token.group(1) is not None:
            out.append(bytes(token.group(1), "utf-8").decode("unicode_escape"))
        elif token.group(2) in macros:
            out.append(literal(macros[token.group(2)]))
    return "".join(out)

shaders = {}
for m in re.finditer(r'static const char \*(\w+)\s*=\s*((?:[^;"]|"(?:[^"\\]|\\.)*")*);', source):
    name, body = m.group(1), m.group(2)
    if name.endswith("_SRC"):
        shaders[name] = literal(body)

assert shaders, "no shaders found"
failed = 0
with tempfile.TemporaryDirectory() as tmp:
    for name, text in shaders.items():
        stage = "vert" if name == "VERT_SRC" else "frag"
        header = "#version 100\n" + ("#define SAMPLES 8\n" if name == "FX_AO_SRC" else "")
        # A fragment shader without its own precision default needs none here: the sources declare it.
        path = Path(tmp) / f"{name}.{stage}"
        path.write_text(header + text)
        result = subprocess.run(["glslangValidator", str(path)], capture_output=True, text=True)
        if result.returncode != 0:
            failed += 1
            print(f"FAILED {name}:\n{result.stdout}{result.stderr}")
        else:
            print(f"ok {name}")
sys.exit(1 if failed else 0)
