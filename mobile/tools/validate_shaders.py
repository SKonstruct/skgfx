#!/usr/bin/env python3
"""Compiles the GLSL ES shaders embedded in mobile/skgfx.c with the reference compiler (glslangValidator).

The shaders are C string literals, some built from #define'd fragments; this expands them the way the C compiler would,
prepends the version and the defines skgfx.c puts in front of it (one set per quality, see DEFINES), and validates
each as a fragment or vertex shader.
Usage: validate_shaders.py [path/to/skgfx.c]. Needs glslangValidator on the PATH.
"""
import re
import subprocess
import sys
import tempfile
from pathlib import Path

source = Path(sys.argv[1] if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent / "skgfx.c").read_text()

# What skgfx.c defines in front of a shader, one entry per variant.
DEFINES = {
    "FX_AO_SRC": ["#define SAMPLES 6\n"],
    "FX2_LIGHT_SRC": [
        f"{more}#define SLICES {slices}\n#define STEPS {steps}\n#define SHADOW_STEPS {shadow}\n"
        for more, slices, steps, shadow in (
            ("", 1, 3, 10),
            ("#define BOUNCE\n", 2, 4, 14),
            ("#define MIRROR\n#define BOUNCE\n", 3, 5, 22),
        )
    ],
    "FX2_BLUR_SRC": ["", "#define MIRROR\n"],
    "FX2_QUARTER_SRC": ["", "#define SOLID\n"],
    "FX2_FINAL_SRC": [
        "",
        "#define SOLID\n#define RELIEF\n#define RIM\n",
        "#define MIRROR\n#define SOLID\n#define RELIEF\n#define RIM\n#define HAZE\n",
    ],
}
# Those that write several textures at once are GLSL ES 3.00, behind the words FRAG_ES3 maps to it.
ES3 = {"FX2_LIGHT_SRC", "FX2_BLUR_SRC"}

# #define NAME "a" "b" \ "c" (continued lines) -> NAME: text
macros = {}
for m in re.finditer(r'^#define\s+(\w+)\s+((?:[^\n]*\\\n)*[^\n]*)$', source, re.M):
    body = m.group(2).replace("\\\n", " ")
    if '"' in body:
        macros[m.group(1)] = body

def literal(body):
    """The text of a run of string literals and macro names, joined."""
    out = []
    body = re.sub(r'("(?:[^"\\]|\\.)*")|//[^\n]*', lambda m: m.group(1) or "", body)
    for token in re.finditer(r'"((?:[^"\\]|\\.)*)"|(\w+)', body):
        if token.group(1) is not None:
            out.append(bytes(token.group(1), "utf-8").decode("unicode_escape"))
        elif token.group(2) in macros:
            out.append(literal(macros[token.group(2)]))
        else:
            sys.exit(f"unknown name {token.group(2)} between string literals")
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
        for variant, defines in enumerate(DEFINES.get(name, [""])):
            path = Path(tmp) / f"{name}.{variant}.{stage}"
            version = literal(macros["FRAG_ES3"]) if name in ES3 else "#version 100\n"
            path.write_text(version + defines + text)
            result = subprocess.run(["glslangValidator", str(path)], capture_output=True, text=True)
            label = f"{name} #{variant}" if name in DEFINES else name
            if result.returncode != 0:
                failed += 1
                print(f"FAILED {label}:\n{result.stdout}{result.stderr}")
            else:
                print(f"ok {label}")
sys.exit(1 if failed else 0)
