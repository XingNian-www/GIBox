"""Create a disposable, synthetic device profile. Never install this in a game."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import zlib


def crc32c(data):
    value = 0xffffffff
    for byte in data:
        value ^= byte
        for _ in range(8):
            value = (value >> 1) ^ (0x82f63b78 if value & 1 else 0)
    return "%08x" % (value ^ 0xffffffff)


def overrides(directory, manifest, file):
    source, = [directory / item["file"] for item in manifest['gpuIncludes']
               if item['path'].lower().endswith("\\" + file.lower() + ".ini")]
    result = {"Texture": [], "Shader": []}
    for kind, value in re.findall(r"^\[(Texture|Shader)Override[^\]]*\]\s*hash\s*=\s*([0-9a-f]+)",
                                  source.read_text(encoding="utf-8-sig"), re.M):
        result[kind].append(value)
    return result


def prepare(pack: Path, output: Path):
    root = output / ".vulkan-default-libraries"
    shutil.copytree(pack, root)
    shutil.copyfile(Path(__file__).resolve().parents[1] / "app/src/main/assets/validation/public.ini",
                    output / "probe.ini")
    # Same package shape as PublicValidation.Probe -> Importer.convertAuto.
    # Always exercise original INI verification, including library flags.
    name = "GIBox-Public-Test"
    model = output / "models" / name
    model.mkdir(parents=True)
    source = (output / "probe.ini").read_text(encoding="utf-8")
    # Match the actual bytes of the two triangles and the unused prefix in the GPU test.
    index_hash = crc32c(bytes(v for i in (0, 0, 0, 0, 1, 2, 3, 4, 5) for v in (i, 0)))
    source += f"\n[TextureOverrideVerify1]\nhash = {index_hash}\nmatch_first_index = 3\nrun = CommandListCheck\n"
    (model / "source.ini").write_text(source, encoding="utf-8")
    (model / "texture.json").write_text(json.dumps({
        "format": "gibox-texture-mod", "version": 3, "name": name, "generation": "test",
        "character": {"id": 0}, "gpuIni": "source.ini", "textures": [],
        "variants": {"vars": [{"name": "$step", "values": list(range(8))}], "default": {"$step": 0}},
        "diag": {"format": "gibox-texture-diag", "version": 1, "name": name, "rules": [
            {"section": "TextureOverrideVerify1", "hash": index_hash, "first": 3, "kind": "control"}]},
    }), encoding="utf-8")
    # Same original INI consumer on both sides of a performance comparison.
    # Does not require a synthetic shader mapping or newer Offset extensions.
    consumer = output / "models" / "SharedConsumer"
    consumer.mkdir(parents=True)
    manifest = json.loads((model / "texture.json").read_text(encoding="utf-8"))
    manifest["name"] = manifest["diag"]["name"] = consumer.name
    manifest["diag"]["rules"][0]["hash"] = "13572468"
    (consumer / "texture.json").write_text(json.dumps(manifest), encoding="utf-8")
    (consumer / "source.ini").write_text(r"""[Constants]
global $step = 0
global $frames = 0
global $state = 0
[Present]
$frames = $frames + 1
$state = $\global\tracking\swimming + $\global\HealthBar\health
[TextureOverrideVerify1]
hash = 13572468
match_first_index = 3
$step = 1
""", encoding="utf-8")
    path = root / "texture.json"
    meta = json.loads(path.read_bytes())
    stages = []
    meta['gpuShaderAliases'] = stages

    def compile_stage(name, source):
        file = output / name
        file.write_text("#version 450\n" + source, encoding="utf-8")
        binary = str(file) + '.spv'
        subprocess.run([os.getenv("GIBOX_GLSLANG", "glslangValidator"), "-V", "--target-env", "vulkan1.1",
                        str(file), "-o", binary], check=True, stdout=subprocess.DEVNULL)
        subprocess.run([os.getenv("GIBOX_SPIRV_VAL", "spirv-val"), "--target-env", "vulkan1.1", binary], check=True)
        data = Path(binary).read_bytes()
        return dict(entry='main', android=crc32c(data), crc32="%08x" % zlib.crc32(data), bytes=len(data),
                    evidence="synthetic regression fixture only")

    compile_stage("stream.comp", """
        layout(local_size_x=64) in;
        layout(set=0,binding=0,std430) readonly buffer Positions { float p[]; };
        layout(set=0,binding=1,std430) readonly buffer Weights { float w[]; };
        layout(set=0,binding=2,std430) readonly buffer Bones { mat4 m[]; };
        layout(set=0,binding=3,std430) writeonly buffer Output { float v[]; };
        layout(set=1,binding=0) uniform Count { uint n; };
        void main(){
          uint i=gl_GlobalInvocationID.x, j=i*10;
          if(i>=n)return;
          vec4 t=m[0]*vec4(p[j],p[j+1],p[j+2],1)*w[i*8];
          v[j]=t.x;v[j+1]=t.y;v[j+2]=t.z;
          for(uint k=3;k<10;k++)v[j+k]=p[j+k];
        }
    """)
    compile_stage("stream.vert", """
        layout(location=0) in vec3 p;
        void main(){gl_Position=vec4(p,1);}
    """)
    compile_stage("stream.frag", """
        layout(location=0) out vec4 color;
        void main(){color=vec4(1);}
    """)
    positions = b"".join(struct.pack("<10f", x, y, 0, 0, 0, 1, 1, 0, 0, 1)
                         for x, y in ((-1, -1), (3, -1), (-1, 3)))
    weights = struct.pack("<8f", 1, 0, 0, 0, 0, 0, 0, 0) * 3
    blend = crc32c(weights + struct.pack("<6I", len(weights), 0, 1, 0, 0, 0))
    stream = crc32c(positions + struct.pack("<6I", len(positions), 0, 1, 0, 0, 0))
    model = output / "models" / "Stream"
    model.mkdir()
    (model / "source.ini").write_text(f"""[Constants]
global persist $colour = 0
global $active = 0
global $done = 0
global $verified = 0
[KeyChoose]
condition = $active == 1
key = 0
type = cycle
$colour = 0,1
[Present]
post $active = 0
[TextureOverrideInput]
hash = {stream}
match_priority = 1
run = CommandListMark
post $done = $active
[TextureOverrideWeight]
hash = {blend}
filter_index = 77
$verified = 1
[CommandListMark]
$verified = 0
pre checktextureoverride = vb1
if index_count == 3 && vb1 == 77 && $verified == 1
    $active = 1
endif
""", encoding="utf-8")
    (model / "texture.json").write_text(json.dumps({
        "format": "gibox-texture-mod", "version": 3, "name": "Stream", "generation": "stream",
        "character": {"id": 0}, "gpuIni": "source.ini", "textures": [],
        "variants": {"vars": [{"name": "$colour", "values": [0, 1]}], "default": {"$colour": 0}},
        "diag": {"format": "gibox-texture-diag", "version": 1, "name": "Stream", "rules": [
            {"section": "TextureOverrideInput", "hash": stream, "first": -1, "kind": "control"},
            {"section": "TextureOverrideWeight", "hash": blend, "first": -1, "kind": "control"}]},
    }), encoding="utf-8")

    # Same key, different position data. A hit in Stream must not unlock this engine.
    sibling = model.with_name("Unrelated")
    sibling.mkdir()
    different = crc32c(bytes(len(positions)) + struct.pack("<6I", len(positions), 0, 1, 0, 0, 0))
    for file in ("source.ini", "texture.json"):
        text = (model / file).read_text(encoding="utf-8")
        (sibling / file).write_text(text.replace(stream, different).replace('"Stream"', '"Unrelated"'), encoding="utf-8")

    compile_stage("quad.vert", """
        void main(){
          vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
          gl_Position = vec4(2*p-1,0.0,1.0);
        }
    """)
    # Use all actual public vertex group names. These contracts only certify
    # the generated inputs in this temporary directory, never game pipelines.
    source, = [root / item["file"] for item in meta["gpuIncludes"]
               if item["path"].lower().endswith("\\offset.ini")]
    groups = re.findall(r"^\[ShaderRegex([a-zA-Z]+)\]$", source.read_text(encoding="utf-8-sig"), re.M)
    assert len(set(groups)) == len(groups) == 14
    passes = []
    block = lambda member: dict(set=0, binding=8, member=member)
    compile_stage("position.frag", """
        layout(location=0) flat in vec4 point;
        layout(location=1) in vec4 previous;
        layout(location=0) out vec4 color;
        void main(){color=vec4(point.xyz, 1.0 + previous.y);}
    """)
    compile_stage("bias.vert", """
        layout(location=0) in vec3 p;
        layout(std140,set=0,binding=8) uniform Scene { mat4 object; mat4 view; } b;
        void main(){gl_Position=b.object*vec4(p,1.0)+b.view[3];}
    """)
    for i, name in enumerate(groups):
        # Two equivalent transforms, register reassignment, a structured
        # branch, distinct history, and a second output unrelated to position.
        current = "b.object * vec4(position, 1.0)"
        if i % 2:
            current = """vec4((b.object[1].xyz * position.y + b.object[0].xyz * position.x)
                         + b.object[2].xyz * position.z + b.object[3].xyz,1.0)"""
        stage = compile_stage("position" + str(i) + ".vert", """
            layout(location=0) in vec3 position;
            layout(std140,set=0,binding=8) uniform Scene {
             mat4 object; mat4 view; mat4 old; mat4 prior;
            } b;
            layout(location=0) flat out vec4 point;
            layout(location=1) out vec4 previous;
            void main(){
              if (position.z > %.1f) { point=vec4(0.0); }
              vec4 world = %s;
              gl_Position = b.view * world;
              point = vec4(world.xyz - position.xyz,1.0);
              previous = b.prior * (b.old * vec4(position,1.0)) - vec4(position,0.0);
            }
        """ % (100 + i, current))
        passes.append(dict(**stage, pc=name, transforms=[
            dict(input=0, model=block(0), view=block(1)),
            dict(input=0, model=block(2), view=block(3), historyOutput=1)]))
    meta["gpuOffsetGroups"] = [dict(name="world", evidence="synthetic world and motion pass family",
                                    complete=True, passes=passes)]
    tracking = overrides(root, meta, 'tracking')
    assert (len(tracking['Texture']), len(tracking['Shader'])) == (9, 6)
    # Two presentation variants for the first PC shader and one unrelated pipeline.
    for i, shader in enumerate(tracking['Shader'] + [tracking['Shader'][0], None]):
        info = compile_stage(f"sample{i}.frag", """
            layout(set=0,binding=5) uniform sampler2D pictures[2];
            layout(location=0) out vec4 color;
            void main(){color=texture(pictures[1], vec2(0.5))*vec4(1.0,%s,1.0,1.0);}
        """ % ((i + 1) / 16))
        if shader:
            stages.append(dict(**info, pc=shader, textures=[dict(slot=0, set=0, binding=5, element=1, region="full")]))
    # One mobile shader can serve distinct PC rules, selected by the sampled texture.
    stages[2]["byTexture"] = [dict(hash=tracking["Texture"][i+4], shader=tracking["Shader"][i]) for i in (2, 3)]
    uv = compile_stage("atlas.vert", """
        layout(location=2) in vec2 coord;
        layout(location=1) out vec2 uv;
        void main(){
          vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
          gl_Position = vec4(2*p-1,0,1);
          uv=coord;
        }
    """)
    atlas_ps = compile_stage("atlas.frag", """
        layout(location=1) in vec2 uv;
        layout(set=0,binding=5) uniform sampler2D pictures[2];
        layout(location=0) out vec4 color;
        void main(){color=texture(pictures[1],uv);}
    """)
    data = bytes([10,255,51,255]*2 + [80,255,51,255]*2)*4
    atlas = dict(android=crc32c(data), format=37, width=4, height=4, mips=1, vertex=dict(**uv, location=2),
                 evidence="synthetic left half only", rects=[[0,0,2,4]])
    stages.append(dict(**atlas_ps, pc=tracking["Shader"][0], textures=stages[0]["textures"],
                       byTexture=[dict(hash=tracking["Texture"][4], shader=tracking["Shader"][0], atlas=atlas)]))
    health = overrides(root, meta, "HealthBar")
    assert (len(health["Texture"]), len(health["Shader"])) == (1, 1)
    field = dict(slot=0, element=33, set=0, binding=7, byte=36, predicate="normalized-threshold",
                 orderEvidence="synthetic PC draw order fixture")
    for key, var in (("count", "barcount"), ("total", "total"), ("adjust", "bondoflifeactive"), ("active", "hpactive")):
        field[key] = "$\\global\\healthbar\\" + var
    for name, expr in (("bar", "b.ratio.y"), ("unrelated", "b.ratio.x")):
        info = compile_stage(name + ".frag", """
            layout(std140,set=0,binding=7) uniform Bar {
                float pad0; float _IsUnderWaterRenderMode; vec4 pad; vec4 ratio;
            } b;
            layout(location=0) out vec4 color;
            void main(){color=vec4(b.ratio.y,gl_FragCoord.x/32.0 <= %s ? 1.0:0.0,%s,1);}
        """ % (expr, "b._IsUnderWaterRenderMode" if name == "unrelated" else "0"))
        if name == "bar":
            stages.append(dict(**info, pc=health["Shader"][0], textures=[], fields=[field]))
    # Require bond detection to go through a sampled slot of the synthetic HUD.
    for stage in stages:
        if stage["pc"] == tracking["Shader"][0]:
            stage["textures"][0]["observe"] = health["Texture"]
    # The diagnostic hint must not register a new override, including for
    # descriptor arrays where the first image is a different texture.
    meta["gpuValidationTextures"] = [atlas["android"]]
    # Index 9 deliberately has no rule. The last slot is the bond icon.
    textures = tracking["Texture"] + [None] + health["Texture"]
    for index, pc in enumerate(textures):
        if pc is None:
            continue
        data = bytes([index + 1, 255, 51, 255]) * 16
        meta["gpuTextureAliases"].append(dict(pc=pc, android=crc32c(data), width=4, height=4, mips=1, format=37,
                                              asset="offscreen", sha256=hashlib.sha256(data).hexdigest()))
    path.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
    return len(passes)


def validate_driver_variants(root: Path, expected: int):
    """Check the actual generated modules in addition to the source fixtures."""
    originals = {p.read_bytes() for p in root.glob("*.spv")}
    variants = {p.read_bytes(): p for p in (root / "driver").glob("*.spv")}
    generated = [p for code, p in variants.items() if code not in originals]
    if len(generated) < expected:
        raise RuntimeError(f"Observed {len(generated)} generated modules for {expected} Offset passes")
    for path in generated:
        subprocess.run([os.getenv("GIBOX_SPIRV_VAL", "spirv-val"), "--target-env", "vulkan1.1", path], check=True)
    print(f"SPIR-V driver variants: {len(generated)} PASS (spirv-val, Vulkan 1.1)")
