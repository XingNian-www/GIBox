"""Run after tools/test_host.py. Pass the folder containing the seven local ZIPs."""
from pathlib import Path
from subprocess import run
import os
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def require(condition, detail):
    if not condition:
        raise RuntimeError(detail)


def main(folder, temp):
    classes = ROOT / 'build/host/classes'
    run(['javac', '-cp', classes, '-d', temp, 'tests/IniSamplePack.java'], cwd=ROOT, check=True)
    probe = temp / 'probe'
    run(['g++', '-std=c++17', '-DGIBOX_HOST_TEST', '-Iapp/src/main/cpp', '-Ithird_party/bcdec',
         'tests/ini_pass_probe.cpp', '-o', probe], cwd=ROOT, check=True)
    reports = []
    for i, archive in enumerate(sorted(folder.glob('*.zip'))):
        source = temp / str(i)
        with zipfile.ZipFile(archive) as package:
            package.extractall(source)
        entries = {p.parent for p in source.rglob('*.ini')
                   if not any(s.lower().startswith('disabled') for s in p.parts)
                   and b'vb0' in p.read_bytes().lower() and b'drawindexed' in p.read_bytes().lower()}
        for j, entry in enumerate(sorted(entries)):
            output = temp / f'out-{i}-{j}'
            run(['java', '-cp', os.pathsep.join(map(str, [classes, temp])), 'com.gibox.tool.IniSamplePack',
                 entry, output], check=True)
            report = run([probe, output], stdout=-1, text=True, check=True).stdout
            print(report, end='')
            reports.append(report)
    text = '\n'.join(reports)
    for name in ('Skirk Ultimate', 'merged.ini', 'Escoffier.ini', 'Nicole.ini', 'LumineSkin.ini',
                 'Vesna.ini', 'Odette.ini', 'Vodyanitsa.ini', 'VodyanitsaTail.ini'):
        require(any(r.splitlines()[0].endswith(name) if name.endswith('.ini') else name in r.splitlines()[0]
                    for r in reports), name)
    for form in ('skin1', 'skin4'):
        for press, changed in enumerate([0, 34, 0], 1):
            expected = f'{form} KeyLock press={press} changed guards={changed}'
            require(expected in text, expected)
    for part in ('skin1', 'VesnaBodyA', 'VodyanitsaBodyA'):
        require(f'{part} KeyHelp press=1 changed guards=1' in text, part)
    expected = 'OdetteBodyE ranges: 4146@8634 3894@12780 4020@17280 7080@1554 4461@25938'
    require(expected in text.splitlines(), expected)
    for line in text.splitlines():
        if ' unsupported: ' in line:
            require('SkirkLimbsBodyHeadDiffuse' in line, line)
    print(f'INI sample regression PASS ({len(reports)} entries, mock textures)')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as directory:
        main(Path(sys.argv[1]).resolve(), Path(directory))
