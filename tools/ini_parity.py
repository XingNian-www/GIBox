"""Host parser parity, not a PC execution test. See docs/ini-parity.md.
GIBOX_INI_CORPUS=/path/to/mod-or-zip python3 tools/ini_parity.py --build
"""
import argparse
import json
import os
from pathlib import Path
import random
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / 'build/host'
SEED = 0xA7847EAE
LIMIT = 4 << 20


def build_reference(path):
    import hashlib
    raw=Path(path).read_bytes()
    if hashlib.sha256(raw).hexdigest()!='a17a6f85856d4a2337904664e0585f641ed30a12321ca7d1b0c09844a120054a':
        raise SystemExit('Expected unmodified XXMI IniHandler.cpp at a7847eae (SHA-256 mismatch)')
    lines=raw.decode('utf-8').split('\n')
    ranges=[(39,219),(268,277),(367,452),(479,632)]
    code='\n'.join('\n'.join(lines[a-1:b]) for a,b in ranges)
    # MSVC permits non-const string literals and false for null pointers. GCC does not.
    code=code.replace('wchar_t *section;', 'const wchar_t *section;').replace('return false;\n}\n\nstatic const wchar_t* SectionPrefix(', 'return nullptr;\n}\n\nstatic const wchar_t* SectionPrefix(')
    (OUT/'xxmi_parser.inc').write_text(code,encoding='utf-8')
    subprocess.run(['g++','-std=c++17','-DGIBOX_HOST_TEST','-Iapp/src/main/cpp','-I',OUT,
                    'tests/ini_ref.cpp','-o',OUT/'ini_ref'],cwd=ROOT,check=True)


def comparable(snapshot):
    # Upstream stores a case-insensitively ordered map, not source positions or translated warnings.
    return {s['name']:[s['ns'],s['path'] or s['ns'],[[l[2],l[3],l[5],l[6]] for l in s['lines']]]
            for s in snapshot['sections']}


def samples():
    yield 'root', [['', '[KeyA]\nkey = ;\n[keya]\nkey = 5\n[Present]\nif $x\n[Present]\nendif']]
    yield 'headers', [['A', '\ufeff ; comment\r\n\t[ KeyX ] ; tail\r\nkey = ;\nback = alt ;\nkey=\n[ResourceX\nfilename=a;b.dds\n']]
    yield 'scope', [['A','namespace=Foo\ncondition=0\n[Constants]\nglobal $x\n[KeyX]\nkey = 1'],
                    ['B','namespace=FOO\n[constants]\n$x=1\n[keyx]\nkey = 2']]
    yield 'invalid', [['A','bad\nbad\n[?]\na\n= ;\n[Profile]\nno equals\n[CommandListX]\nif $a == 1\nendif']]
    yield 'unicode', [['中文.ini','\ufeff[ResourceÉ]\nfilename=\ufeff中文.dds\n[Resourceé]\nfilename=a=b.dds']]
    for f in sorted((ROOT/'tests/fixtures').rglob('*.ini')):
        yield str(f.relative_to(ROOT)), [[f.name, f.read_bytes().decode()]]
    yield 'unnamed', [['A','[]\nkey=x\n[ResourceA]\nif $x == 1\nfilename=a\nelse\nfilename=b\nendif']]
    rng = random.Random(SEED)
    pick = rng.choice
    names = 'KeyA keya KeyB ResourceX Present Constants CommandListFoo TextureOverrideY ShaderRegexA CustomShaderA ShaderOverrideA Profile IncludeA Unknown'.split()
    for i in range(2000):
        files = []
        for j in range(rng.randint(1,3)):
            path = pick(['', 'Mods\\%d.ini'%j, '中文.ini'])
            rows = [pick(['namespace = X','namespace=x','namespace=','condition = 1',';header',''])]
            for _ in range(rng.randint(1,5)):
                rows.append(pick(['[',' [ ','\t[']) + pick(names) + pick([']','] ; trailing',' ]xx','',']]']))
                for _ in range(rng.randint(0,4)):
                    rows.append(pick([' ','\r','\t','']) + pick(['key=;', 'key = ctrl ;','x=a;b','filename = 中文.dds',
                        'if $x == 1','endif',';ignored','bad','key= ','=x','a=\ufeffb','\vkey=x','x=1=2','back=alt 1']))
            files.append([path,pick(['','\ufeff']) + pick(['\n','\r\n']).join(rows)])
        yield 'seed=%x case=%d'%(SEED,i), files


def corpus(root):
    # Each file is checked independently, including disabled examples. Never extract assets.
    def checked(name, data):
        if len(data)>LIMIT:
            raise ValueError(f'INI exceeds 4 MiB: {name}')
        return name, [[name.replace('/', '\\'),data.decode('utf-8',errors='replace')]]
    for f in sorted(root.rglob('*')) if root.is_dir() else [root]:
        if not f.is_file() or f.is_symlink():
            continue
        if f.suffix.lower()=='.ini':
            with f.open('rb') as stream:
                yield checked(str(f.relative_to(root.parent)),stream.read(LIMIT+1))
        elif f.suffix.lower()=='.zip':
            with zipfile.ZipFile(f) as z:
                for info in z.infolist():
                    if info.filename.lower().endswith('.ini'):
                        with z.open(info) as stream:
                            yield checked(f.name+'/'+info.filename,stream.read(LIMIT+1))


def diff(a,b,path='$'):
    if type(a)==type(b):
        if isinstance(a,dict) and a.keys()==b.keys():
            for key in a:
                if a[key]!=b[key]: return diff(a[key],b[key],path+'.'+key)
        if isinstance(a,list):
            for i,(x,y) in enumerate(zip(a,b)):
                if x!=y: return diff(x,y,f'{path}[{i}]')
            return f'{path}: length {len(a)} vs {len(b)}'
    return f'{path}: {repr(a)[:200]} vs {repr(b)[:200]}'


def check(batch):
    data = ''.join(json.dumps(files,ensure_ascii=False)+'\n' for _,files in batch).encode()
    def dump(cmd):
        rows = subprocess.check_output(cmd,input=data).split(b'\n')
        if len(rows)!=len(batch)+1 or rows[-1]: raise ValueError(f'incomplete dump: {cmd}')
        return rows
    cpp = dump([OUT/'ini_dump'])
    java = dump(['java','-cp',OUT/'classes','com.gibox.tool.IniDump'])
    ref = dump([OUT/'ini_ref']) if REFERENCE else None
    for i,((label,files),a,b) in enumerate(zip(batch,cpp,java)):
        x,y=json.loads(a),json.loads(b)
        pair='C++ vs Java'
        if x==y and ref is not None:
            x,y=json.loads(ref[i]),comparable(x)
            pair='XXMI vs GIBox'
        if x!=y:
            fail=OUT/'ini-failure.jsonl'
            fail.write_text(json.dumps(files,ensure_ascii=False)+'\n',encoding='utf-8')
            raise SystemExit(f'{label} ({pair}): {diff(x,y)}; replay input: {fail}')


def run(cases):
    batch=[]
    count=size=0
    for label,files in cases:
        batch.append((label,files))
        count+=1
        size+=sum(len(text) for _,text in files)
        if size>=512*1024 or len(batch)>=500:
            check(batch)
            batch=[]
            size=0
    if batch: check(batch)
    return count


REFERENCE=os.getenv('GIBOX_XXMI_INI')
if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--build',action='store_true',help='build standalone dumps without Android SDK or full host tests')
    if parser.parse_args().build:
        OUT=ROOT/'build/ini-standalone'
        classes=OUT/'classes'
        classes.mkdir(parents=True,exist_ok=True)
        src=ROOT/'app/src/main/java/com/gibox/tool'
        subprocess.run(['javac','--release','8','-encoding','UTF-8','-d',classes,src/'Json.java',src/'MigotoIni.java','tests/IniDump.java'],cwd=ROOT,check=True)
        subprocess.run(['g++','-std=c++17','-DGIBOX_HOST_TEST','-Iapp/src/main/cpp','tests/ini_dump.cpp','-o',OUT/'ini_dump'],cwd=ROOT,check=True)
    if REFERENCE: build_reference(REFERENCE)
    n=run(samples())
    extra=0
    if os.getenv('GIBOX_INI_CORPUS'):
        extra=run(corpus(Path(os.environ['GIBOX_INI_CORPUS'])))
        if not extra: raise SystemExit('No INI found in GIBOX_INI_CORPUS')
    engines='Java vs C++ IniSet' + (' vs XXMI a7847eae' if REFERENCE else '')
    print(f'INI parity PASS: {n} cases, {extra} external INIs ({engines}, no condition evaluator)')
