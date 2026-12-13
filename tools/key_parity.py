"""Run after test_host has compiled the Java probes. Upstream sources are optional."""
from pathlib import Path
import hashlib,os,subprocess
out=Path('build/host')
cmd=['g++','-std=c++17','-Iapp/src/main/cpp','-Ibuild/host','tests/key_trace.cpp','-o',out/'key_trace']
def verified(name,digest):
    data=Path(os.environ[name]).read_bytes()
    if hashlib.sha256(data).hexdigest()!=digest:raise SystemExit('Wrong XXMI a7847eae source: '+name)
    return data.decode().split('\n')
upstream=os.getenv('GIBOX_XXMI_OVERRIDE')
if upstream:
    if not os.getenv('GIBOX_XXMI_COMMAND'):raise SystemExit('Set GIBOX_XXMI_COMMAND too')
    k=verified('GIBOX_XXMI_OVERRIDE','82d1719672d92e9180c2c1d9c96a86dd083158dedb5d00aebe759960db8f7434')
    c=verified('GIBOX_XXMI_COMMAND','ce07e1404d6668207a29f64067c294a274ac79ca3a32aee79a5eb0d69bc46aa3')
    (out/'xxmi_key.inc').write_text('\n'.join(k[95:137]+['};']+k[371:428]+c[139:174]+c[2999:3017]))
    cmd.append('-DWITH_XXMI')
subprocess.run(cmd,check=True)
native=subprocess.check_output([out/'key_trace'],text=True).splitlines()
java=subprocess.check_output(['java','-cp',out/'classes','com.gibox.tool.KeyTrace'],text=True).splitlines()
if len(native)!=198 or len(java)!=198:raise SystemExit('Incomplete key trace')
for i,(a,b) in enumerate(zip(native,java)):
    if a!=b:raise SystemExit(f'Key step {i}: native={a}, Java={b}')
print('Key parity PASS: 192 cycle/back steps, 6 hold/toggle steps, 36 nested lists (2-64 levels)'+(' + XXMI cycle and run dispatch' if upstream else ''))
