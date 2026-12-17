#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Compacts the PC hash database of GI-Model-Importer-Assets into app/src/main/assets/pc-hashes.json.

The source: SilentNightSound/GI-Model-Importer-Assets (GPL-3.0), PlayerCharacterData/<name>/hash.json, the hashes the
3DMigoto PC game shows for every playable character: the index buffer of each component, the index where each of its
draws starts (object_indexes, = match_first_index) and the textures each draw binds (Diffuse / LightMap / NormalMap ...).
GIBox keeps what it compares on Android: the index-buffer hash, the starts (and counts where given) and the textures.
Each PC character is tied to the game's AvatarId through the names in Characters.java (outfits by prefix:
AyakaSpringbloom -> ayaka); a name it cannot tie keeps id 0 and is found by its index-buffer hashes instead.

    python3 tools/make_pc_hashes.py <checkout of GI-Model-Importer-Assets> [out.json [part_hashes.json ...]]
"""
import json
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "app", "src", "main", "assets", "pc-hashes.json")
CHARACTERS = os.path.join(HERE, "..", "app", "src", "main", "java", "com", "gibox", "tool", "Characters.java")
HEX8 = re.compile(r"^[0-9a-f]{8}$")


def avatars():
    """AvatarId -> lower-case names (internal model name and aliases) from Characters.java."""
    out = {}
    for m in re.finditer(r'a\((\d{8}),\s*"[^"]*",\s*"([^"]*)",\s*"([^"]*)"\)', open(CHARACTERS, encoding="utf-8").read()):
        out[int(m.group(1))] = [w for w in (m.group(2) + " " + m.group(3)).lower().split() if w]
    return out


def avatar_of(folder, table):
    """The AvatarId of a PC folder: a name equal to it, else the longest name it starts with (an outfit)."""
    f = folder.lower()
    exact = [i for i, names in table.items() if f in names]
    if len(exact) == 1:
        return exact[0], "name"
    best, hit = 0, []
    for i, names in table.items():
        for n in names:
            if len(n) >= 4 and f.startswith(n):
                if len(n) > best:
                    best, hit = len(n), [i]
                elif len(n) == best and i not in hit:
                    hit.append(i)
    return (hit[0], "outfit") if len(hit) == 1 else (0, "")


def verified_streams(paths):
    """Join independently documented PC stream roles to complete Android mesh layouts."""
    result = {}
    for path in paths:
        with open(path, encoding="utf-8") as source:
            meshes = json.load(source)["meshes"]
        for mesh in meshes:
            observed = mesh.get("pc_mod_observed") or {}
            entries = observed.get("hashes", [])
            parts = mesh["submeshes"]
            if not parts or any(p["topology"] or p["base_vertex"] for p in parts):
                continue
            for identity in mesh["ib_hashes"]:
                if not identity.get("pc_mod_confirmed"):
                    continue
                ib = identity["ib"]
                matches = [e for e in entries if e["type"] == "ib" and e["hash"] == ib]
                if len(matches) != 1:
                    continue
                ref = matches[0]
                row = dict(ib=ib, vertices=mesh["vertex_count"],
                           indexes=[p["match_first_index"] for p in parts],
                           counts=[p["index_count"] for p in parts])
                for role in ("position", "blend", "texcoord", "draw"):
                    sources = {e["hash"] for e in entries if e["mod_component"] == ref["mod_component"]
                               and e["type"] == role and set(e["source_keys"]).intersection(ref["source_keys"])
                               and HEX8.fullmatch(e["hash"]) and e["hash"] != "00000000"}
                    if len(sources) == 1:
                        row[role + "_vb"] = sources.pop()
                if "position_vb" in row and "blend_vb" in row:
                    if ib in result and result[ib] != row:
                        raise ValueError("Ambiguous PC stream identity " + ib)
                    result[ib] = row
    return [result[key] for key in sorted(result)]


def add_supplement(doc):
    path = os.path.join(HERE, "pc-hashes-supplement.json")
    with open(path, encoding="utf-8") as source:
        supplement = json.load(source)
    chars = doc["characters"]
    existing = {(c["name"].lower(), c["avatar"]) for c in chars}
    for c in supplement["characters"]:
        key = (c["name"].lower(), c["avatar"])
        if key not in existing:
            chars.append(c)
            existing.add(key)
    chars.sort(key=lambda c: c["name"])
    doc["note"] = doc["note"].split("; 7.2 supplement:")[0] + "; 7.2 supplement: " + supplement.get("note", "")
    doc["supplement"] = {"format": supplement.get("format"), "source": supplement.get("source"),
                         "characters": [c["name"] for c in supplement["characters"]]}


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(2)
    src = sys.argv[1]
    out = sys.argv[2] if len(sys.argv) > 2 else OUT
    commit = subprocess.run(["git", "-C", src, "log", "-1", "--format=%H %cs"], capture_output=True, text=True, check=True).stdout.split()
    table = avatars()
    base = os.path.join(src, "PlayerCharacterData")
    chars, untied = [], []
    for folder in sorted(os.listdir(base)):
        p = os.path.join(base, folder, "hash.json")
        if not os.path.isfile(p):
            continue
        comps = []
        for e in json.load(open(p, encoding="utf-8")):
            ib = e.get("ib", "").lower()
            idx = [int(x) for x in e.get("object_indexes", [])]
            tex = [[[t[0], t[2].lower()] for t in sub if HEX8.match(t[2].lower())] for sub in e.get("texture_hashes", [])]
            c = {"name": e.get("component_name", ""), "ib": ib if HEX8.match(ib) else ""}
            for field in ("position_vb", "blend_vb", "draw_vb", "texcoord_vb"):
                value = e.get(field, "").lower()
                if HEX8.fullmatch(value) and value != "00000000":
                    c[field] = value
            # Optional reviewed PC evidence. Only direct matrix array reads with a
            # verified effective view (after overrides) are eligible. Never derive
            # this from the largest vertex-group index or an Android skeleton.
            view = e.get("verifiedDirectMatrixView")
            if (c["ib"] and "position_vb" in c and "blend_vb" in c and isinstance(view, dict)
                    and view.get("stride") == 64 and type(view.get("elements")) is int
                    and 1 <= view["elements"] <= 512):
                c["verifiedDirectMatrixView"] = {"stride": 64, "elements": view["elements"]}
            if c["ib"]:
                c["indexes"] = idx
            if e.get("object_index_counts"):
                c["counts"] = [int(x) for x in e["object_index_counts"]]
            c["textures"] = tex
            comps.append(c)
        aid, how = avatar_of(folder, table)
        if not aid:
            untied.append(folder)
        chars.append({"name": folder, "avatar": aid, "components": comps})
    doc = {"format": "gibox-pc-hashes", "version": 1,
           "source": "https://github.com/SilentNightSound/GI-Model-Importer-Assets", "commit": commit[0], "date": commit[1],
           "path": "PlayerCharacterData/*/hash.json", "license": "GPL-3.0",
           "note": "index-buffer hash, draw starts (match_first_index) and texture hashes of each component as the PC game shows them; avatar 0 = not tied to an AvatarId by name",
           "characters": chars}
    add_supplement(doc)
    # Optional part_hashes.json exports provide streams missing upstream.
    if sys.argv[3:]:
        doc["verifiedStreams"] = verified_streams(sys.argv[3:])
    elif os.path.isfile(out) and os.path.getsize(out):
        with open(out, encoding="utf-8") as prior:
            streams = json.load(prior).get("verifiedStreams")
        if streams:
            doc["verifiedStreams"] = streams
    with open(out, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))
        f.write("\n")
    n = sum(len(c["components"]) for c in chars)
    print("%d characters, %d components -> %s (%d bytes); not tied to an AvatarId: %s" % (len(chars), n, out, os.path.getsize(out), ", ".join(untied) or "none"))


if __name__ == "__main__":
    main()
