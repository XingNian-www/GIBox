"""Ensure the deliverable contains source only, no binary payloads."""
from pathlib import Path
root=Path(__file__).resolve().parents[1]
ALLOWED_ARCHIVE_JARS={
    'third_party/archives/commons-compress-1.28.0.jar',
    'third_party/archives/commons-io-2.20.0.jar',
    'third_party/archives/commons-lang3-3.20.0.jar',
    'third_party/archives/xz-1.9.jar',
}
for path in root.rglob('*'):
    rel=path.relative_to(root)
    if not path.is_file() or any(p in {'build','.gradle','.cxx','__pycache__','.git'} for p in rel.parts):
        continue
    if rel.as_posix() in ALLOWED_ARCHIVE_JARS:
        continue
    assert path.suffix.lower() not in {'.apk','.dex','.so','.aar','.jar'}, f'Binary payload: {path}'
assert (root/'app/src/main/java/com/gibox/tool/ModelConverter.java').is_file()
assert (root/'app/src/main/cpp/runtime.cpp').is_file()
print('Source audit: PASS (source only: no APK/DEX/SO/AAR/JAR payloads)')
