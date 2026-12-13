"""Ensure the deliverable contains source only, no binary payloads."""
from pathlib import Path
root=Path(__file__).resolve().parents[1]
for path in root.rglob('*'):
    if not path.is_file() or any(p in {'build','.gradle','.cxx','__pycache__','.git'} for p in path.relative_to(root).parts):
        continue
    assert path.suffix.lower() not in {'.apk','.dex','.so','.aar','.jar'}, f'Binary payload: {path}'
assert (root/'app/src/main/java/com/gibox/tool/ModelConverter.java').is_file()
assert (root/'app/src/main/cpp/runtime.cpp').is_file()
# Guard against the old ad-hoc INI scanners, not unrelated formats such as modelswap.txt.
import re
for path in (root/'app/src/main/java').rglob('*.java'):
    if path.name == 'MigotoIni.java': continue
    code = path.read_text(encoding='utf-8')
    if 'ModConfig.source(' in code or path.stem in {'ModelConverter','KeyBinds','ModConfig','Characters'}:
        if re.search(r'''\.indexOf\(\s*['\"];['\"]\s*\)''',code) or any(x in code for x in (r'.split("\\r?\\n")',r'.split("\r?\n")')):
            raise SystemExit(f'{path}: use MigotoIni instead of splitting INI lines or truncating at semicolons')
print('Source audit: PASS (source only; INI scanner guard)')
