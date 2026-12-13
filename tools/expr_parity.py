"""Compare Java conditions with native execution and optional upstream operators and IfCommand.
Run tools/test_host.py first. GIBOX_XXMI_COMMAND points at pinned DirectX11/CommandList.cpp.
"""
import hashlib
import os
from pathlib import Path
import random
import subprocess

ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/'build/host'
SHA='ce07e1404d6668207a29f64067c294a274ac79ca3a32aee79a5eb0d69bc46aa3'
SEED=0xa7847eae


def build(name):
    subprocess.run(['g++','-std=c++17','-DGIBOX_HOST_TEST','-fno-strict-aliasing','-Iapp/src/main/cpp',
                    '-I',OUT,'tests/'+name+'.cpp','-o',OUT/name],cwd=ROOT,check=True)


def reference(path):
    raw=Path(path).read_bytes()
    if hashlib.sha256(raw).hexdigest()!=SHA:
        raise SystemExit('Expected XXMI a7847eae CommandList.cpp (SHA-256 mismatch)')
    lines=raw.decode('utf-8').split('\n')
    # Keep upstream computations, not factories, logging, DirectX or non-deterministic random().
    ops=[line for line in lines[5180:5253] if line.startswith('DEFINE_OPERATOR(') and 'random_operator' not in line]
    if len(ops)!=47:  raise ValueError('Unexpected XXMI operator count: '+str(len(ops)))
    code='\n'.join(ops+lines[5841:5854]+lines[9449:9476]+lines[1594:1599])
    code=code.replace('min(rhs, 1.0)','min(double(rhs), 1.0)')
    (OUT/'xxmi_expr.inc').write_text(code,encoding='utf-8')
    build('expr_ref')


def samples():
    # Infix, independent postfix reference. Unparenthesised cases lock in pass order and associativity.
    yield from [('$a / 2', '$a 2 /'),('1 / 2 > 0','1 2 / 0 >'),('2**3**2','2 3 2 ** **'),
                ('2*3**2','2 3 2 ** *'),('-2**2','2 u- 2 **'),('2**-1','2 1 u- **'),
                ('-7//2','7 u- 2 //'),('-7%3','7 u- 3 %'),('-0.0 === 0','0.0 u- 0 ==='),
                ('-0.0 !== 0','0.0 u- 0 !=='),('0.1+0.2==0.3','0.1 0.2 + 0.3 =='),
                ('16777217==16777216','16777217 16777216 =='),('1e-7 == 0','1e-7 0 =='),
                ('1 < 2 == 2 < 3','1 2 < 2 3 < =='),('1 + 2 << 1','1 2 + 1 <<'),
                ('1 || 0 && 0','1 0 0 && ||'),('2 & 2 == 2','2 2 2 == &'),('6 ^ 2 & 3','6 2 3 & ^'),
                ('1 | 2 && 0','1 2 | 0 &&'),('0x1f + 0b11','31 3 +'),('!$a + 1','$a u! 1 +'),
                ('~0','0 ~'),('+$a','$a u+'),('1/0','1 0 /'),('0/0 != 0/0','0 0 / 0 0 / !=')]
    for fn,arg in [('abs','-2.5'),('sign','-2'),('frac','-1.25'),('floor','-0.2'),('round','-2.5'),
                   ('trunc','-0.2'),('ceil','0.4'),('sqrt','16'),('rsqrt','4'),('countbits','13'),
                   ('saturate','2'),('exp','0'),('exp2','3'),('log','1'),('log2','8'),('cos','0'),
                   ('sin','0'),('tan','0'),('asin','0'),('acos','1'),('atan','0')]:
        yield f'{fn}({arg})',f'{arg} {fn}'
    rng=random.Random(SEED)
    seen=set()
    while len(seen)<1500:
        a=rng.choice(['$a','0','1','2.5','7','11','0.125','13','17',str(rng.randrange(1024)/8)])
        op=rng.choice(['+','-','*','/','//','%','<<','>>','&','^','|','**'])
        b=str(rng.randint(1,3))
        if (a,op,b) in seen: continue
        seen.add((a,op,b))
        cmp=rng.choice(['<','<=','>','>=','==','!=','===','!=='])
        c=rng.choice(['0','1','3','0.5','5','9','16'])
        join=rng.choice(['&&','||'])
        d=str(rng.randint(0,4))
        # Equality and relational operators bind more tightly than bitwise &, ^ and |.
        lhs=f'{a} {b} {c} {cmp} {op}' if op in ('&','^','|') else f'{a} {b} {op} {c} {cmp}'
        yield f'{a} {op} {b} {cmp} {c} {join} $a > {d}',f'{lhs} $a {d} > {join}'
        yield f'{a} {op} {b}',f'{a} {b} {op}'


def run(cmd,items):
    data=('\n'.join(items)+'\n').encode()
    result=subprocess.check_output(cmd,input=data).decode().splitlines()
    if len(result)!=len(items): raise SystemExit('Incomplete result from '+str(cmd))
    return [tuple(map(int,row.split())) for row in result]


def main():
    build('expr_dump')
    infix,postfix=zip(*samples())
    path=os.getenv('GIBOX_XXMI_COMMAND')
    if path: reference(path)
    native=run([OUT/'expr_dump'],infix)
    java=run(['java','-cp',OUT/'classes','com.gibox.tool.ExprDump'],infix)
    ref=run([OUT/'expr_ref'],postfix) if path else None
    rounding=[]
    for i,expected in enumerate(java):
        actual=native[i]
        if ref and ref[i]!=actual:
            raise SystemExit(f'case {i} {infix[i]!r} (postfix {postfix[i]!r}): native={actual}, upstream={ref[i]}')
        if actual==expected: continue
        # Math.pow rounds through double; powf can differ by one representable float.
        # Never relax a comparison, a branch, zero, a non-finite value or the native/reference check.
        if (os.getenv('GIBOX_EXPR_STRICT')!='1' and postfix[i].endswith(' **') and expected[1:]==actual[1:] and
                0<min(expected[0],actual[0]) and max(expected[0],actual[0])<0x7f800000 and
                abs(expected[0]-actual[0])==1):
            rounding.append(infix[i])
            continue
        raise SystemExit(f'case {i} {infix[i]!r} (postfix {postfix[i]!r}): bits/pre/post Java={expected}, native={actual}')
    draws=sum(len(row)==4 for row in native)
    print(f'Expression parity PASS: {len(infix)} branches, {draws} draw arguments, {len(infix)-len(rounding)} bit-exact, {len(rounding)} Java pow 1-ULP differences {rounding[:5]}; Java + native'+(' + XXMI operators/IfCommand/VariableAssignment/DrawCommand::eval_args' if ref else ''))


if __name__=='__main__': main()
