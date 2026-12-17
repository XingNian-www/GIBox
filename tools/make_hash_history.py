#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Builds app/src/main/assets/hash-history.json from the GameBanana "7.2 Fix All Character Mods!" script.

Source: GIFixVersion72.py (SilentNightSound / Gustav0 / LeoTorreZ), https://gamebanana.com/tools/16433.
The script fixes old Genshin mod INI hashes in the order 4.1 -> 4.3 -> 4.4-4.7 -> 5.4 -> 7.2. Only the mappings of
playable characters are kept here (PlayerCharacterData for 4.1/4.3, the character blocks of 5.4/7.2, and the character
comments of 4.4-4.7); enemy/NPC/weapon/skill mappings are outside GIBox's role-hash updater.

The extracted old -> new pairs are resolved through the whole chain (a 4.1/4.3 result can still be an old key of a later
fix; e.g. 68416e15 -> 4cc92f60 -> 226f076e), so each old hash maps straight to its final 7.2 hash and updating twice is a
no-op. Each mapping is cross-checked against GIMI Assets' commit history of PlayerCharacterData/*/hash.json and the
current hash table: entries that history confirms are marked "gimi-history"; entries whose target is a current GIMI hash
are "gimi-current"; the 7.2 Odette/Vesna changes (not yet in GIMI Assets) stay "fix-script".

    python3 tools/make_hash_history.py <GIFixVersion72.py> [--gimi-snapshots dir] [--pc-hashes json] [--out json]

--gimi-snapshots expects a directory with pairs.tsv (commit, date, PlayerCharacterData/<name>/hash.json) and files/
named <commit>_<path with / replaced by _> (the snapshots of that file at each change commit). Without it only the script
tables are extracted and every entry is marked "fix-script". --pc-hashes defaults to the bundled pc-hashes.json.
"""
import argparse
import ast
import json
import os
import re
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..")
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "hash-history.json")
PC_HASHES = os.path.join(ROOT, "app", "src", "main", "assets", "pc-hashes.json")
CHARACTERS = os.path.join(ROOT, "app", "src", "main", "java", "com", "gibox", "tool", "Characters.java")
HEX8 = re.compile(r"^[0-9a-f]{8}$")
FIELDS = ("ib", "position_vb", "blend_vb", "draw_vb", "texcoord_vb")

# Comments in old_vs_new (4.4-4.7) -> character folder name (as GIMI Assets and make_pc_hashes name it).
COMMENT_CHARS = (
    ("benny", "Bennett"), ("cyno", "Cyno"), ("fischl", "Fischl"), ("kirara", "Kirara"),
    ("mona cn", "MonaCN"), ("mona global", "Mona"), ("nahida", "Nahida"), ("razor", "Razor"),
    ("xinyan", "Xinyan"), ("cn amber", "AmberCN"), ("global amber", "Amber"), ("xianyun", "Xianyun"),
    ("gaming", "GaMing"), ("layla", "Layla"), ("yelan", "Yelan"), ("lisa", "Lisa"),
    ("venti", "Venti"), ("ning", "Ningguang"), ("diluc", "Diluc"), ("xiao", "Xiao"),
    ("barbara", "Barbara"), ("barbaba", "Barbara"),
)


def avatars():
    """AvatarId -> lower-case names (internal model name and aliases) from Characters.java."""
    out = {}
    for m in re.finditer(r'a\((\d{8}),\s*"[^"]*",\s*"([^"]*)",\s*"([^"]*)"\)', open(CHARACTERS, encoding="utf-8").read()):
        out[int(m.group(1))] = [w for w in (m.group(2) + " " + m.group(3)).lower().split() if w]
    return out


def avatar_of(folder, table):
    f = folder.lower()
    exact = [i for i, names in table.items() if f in names]
    if len(exact) == 1:
        return exact[0]
    best, hit = 0, []
    for i, names in table.items():
        for n in names:
            if len(n) >= 4 and f.startswith(n):
                if len(n) > best:
                    best, hit = len(n), [i]
                elif len(n) == best and i not in hit:
                    hit.append(i)
    return hit[0] if len(hit) == 1 else 0


def comment_character(text):
    low = text.lower()
    for key, char in COMMENT_CHARS:
        if key in low:
            return char
    return ""


def old_vs_new_comments(source):
    """The comment immediately above each "old": "new" pair of the 4.4-4.7 dict, in dict order."""
    start = source.find("old_vs_new = {")
    end = source.find("\n}\n", start)
    comments, pending = {}, ""
    for line in source[start:end].splitlines():
        stripped = line.strip()
        if stripped.startswith("#"):
            pending = stripped.lstrip("# ").strip()
            continue
        m = re.match(r'^\s*"([0-9a-f]{8})"\s*:\s*"([0-9a-f]{8})"', line)
        if m and pending:
            comments[m.group(1)] = pending
    return comments


def parse_tables(source):
    vals = {}
    for node in ast.parse(source).body:
        if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
            if name in ("alljson_41", "alljson_43", "old_vs_new", "old_vs_new_54", "old_vs_new_72"):
                vals[name] = ast.literal_eval(node.value)
    return vals


def nested(doc):
    """5.4 / 7.2 {"Characters": {group: {old: new}}} flattened in dict order with the group name."""
    for category, groups in doc.items():
        for group, hashes in groups.items():
            for old, new in hashes.items():
                yield group, old, new


def extract(source):
    vals = parse_tables(source)
    table = avatars()
    entries, excluded = [], Counter()

    def add(stage, old, new, character, field, path=""):
        old, new = old.lower(), new.lower()
        if not HEX8.match(old) or not HEX8.match(new) or old == new:
            return
        entries.append({"old": old, "stageNew": new, "version": stage, "character": character,
                        "field": field, "sourcePath": path})

    for j in vals["alljson_41"]:
        old, new, path = j.get("old_draw_vb", ""), j.get("new_draw_vb", ""), j.get("path", "")
        if not old or not new:
            continue
        parts = [p for p in path.replace("\\", "/").split("/") if p and p != "."]
        if "PlayerCharacterData" not in parts or "hash.json" not in parts:
            excluded["4.1 non-character"] += 1
            continue
        add("4.1", old, new, parts[parts.index("PlayerCharacterData") + 1], "draw_vb", path)
    for j in vals["alljson_43"]:
        old, new, path = j.get("old_ib", ""), j.get("new_ib", ""), j.get("path", "")
        if not old or not new:
            continue
        parts = [p for p in path.replace("\\", "/").split("/") if p and p != "."]
        if "PlayerCharacterData" not in parts or "hash.json" not in parts:
            excluded["4.3 non-character"] += 1
            continue
        add("4.3", old, new, parts[parts.index("PlayerCharacterData") + 1], "ib", path)
    comments = old_vs_new_comments(source)
    for old, new in vals["old_vs_new"].items():
        note = comments.get(old, "")
        add("4.4-4.7", old, new, comment_character(note), "", note)
    for group, old, new in nested(vals["old_vs_new_54"]):
        char = re.sub(r"(Hair|Helmet)$", "", group)
        field = "blend_vb" if group != char else ""
        add("5.4", old, new, char, field, group)
    for group, old, new in nested(vals["old_vs_new_72"]):
        char = "Vesna" if group.startswith("Vesna") else re.sub(r"(Hair|Wings)$", "", group)
        add("7.2", old, new, char, "", group)
    for e in entries:
        e["avatar"] = avatar_of(e["character"], table) if e["character"] else 0
    return entries, excluded


def resolve_chain(entries):
    """Union graph old -> target across all character stages; returns old -> final and old -> chain."""
    edges = defaultdict(list)
    for e in entries:
        if e["stageNew"] != e["old"] and e["stageNew"] not in [x[0] for x in edges[e["old"]]]:
            edges[e["old"]].append((e["stageNew"], e["version"]))
    targets = {}
    skipped = []
    for old, outs in edges.items():
        distinct = {n for n, _ in outs}
        if len(distinct) > 1:
            skipped.append({"old": old, "targets": sorted(distinct), "reason": "conflicting character mappings"})
        else:
            targets[old] = outs[0][0]

    final, chains = {}, {}

    def walk(old, seen):
        if old in final:
            return final[old]
        if old in seen:
            skipped.append({"old": old, "reason": "cycle"})
            return None
        nxt = targets.get(old)
        if nxt is None:
            return old
        f = walk(nxt, seen | {old})
        return f

    for old in targets:
        f = walk(old, set())
        if f is None or f == old:
            skipped.append({"old": old, "reason": "unresolved"})
            continue
        final[old] = f
        chain, cur = [old], old
        while cur in targets and len(chain) < 16:
            cur = targets[cur]
            chain.append(cur)
        chains[old] = chain
    return final, chains, skipped


def load_snapshots(dir_):
    """Character -> chronological list of hash.json documents from pairs.tsv + files/."""
    pairs = os.path.join(dir_, "pairs.tsv")
    if not os.path.isfile(pairs):
        return {}
    rows = [l.rstrip("\n").split("\t") for l in open(pairs, encoding="utf-8") if l.strip()][::-1]
    bychar = defaultdict(list)
    for sha, date, path in rows:
        if not path.startswith("PlayerCharacterData/") or not path.endswith("/hash.json"):
            continue
        name = path.split("/")[1]
        f = os.path.join(dir_, "files", sha + "_" + path.replace("/", "_"))
        if not os.path.isfile(f):
            continue
        try:
            doc = json.load(open(f, encoding="utf-8-sig"))
        except Exception:
            continue
        if isinstance(doc, list):
            bychar[name].append((date, sha, doc))
    return bychar


def component_map(doc):
    out = {}
    for i, c in enumerate(doc):
        key = c.get("component_name") or ""
        if key in out:
            key += "#" + str(i)
        out[key] = c
    return out


def history_transitions(snapshots):
    """old hash -> [(new, character, component, field, fromDate, toDate)] from consecutive snapshots."""
    trans = defaultdict(list)
    for char, snaps in snapshots.items():
        for i in range(len(snaps) - 1):
            (d1, _, old), (d2, _, new) = snaps[i], snaps[i + 1]
            om, nm = component_map(old), component_map(new)
            for key in set(om) & set(nm):
                oc, nc = om[key], nm[key]
                for field in FIELDS:
                    a, b = (oc.get(field) or "").lower(), (nc.get(field) or "").lower()
                    if a != b and HEX8.match(a) and HEX8.match(b):
                        trans[a].append((b, char, key, field, d1, d2))
    return trans


def history_reaches(trans, start, goal):
    seen, todo = {start}, [start]
    while todo:
        cur = todo.pop()
        if cur == goal:
            return True
        for nxt, *_ in trans.get(cur, []):
            if nxt not in seen:
                seen.add(nxt)
                todo.append(nxt)
    return False


def current_values(path):
    values = defaultdict(list)
    for ch in json.load(open(path, encoding="utf-8")).get("characters", []):
        for c in ch.get("components", []):
            for f in FIELDS:
                v = (c.get(f) or "").lower()
                if v:
                    values[v].append((ch.get("name", ""), c.get("name", ""), f))
    return values


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("script", help="GIFixVersion72.py downloaded from gamebanana.com/tools/16433")
    ap.add_argument("--gimi-snapshots", default="")
    ap.add_argument("--pc-hashes", default=PC_HASHES)
    ap.add_argument("--out", default=OUT)
    args = ap.parse_args()
    source = open(args.script, encoding="utf-8-sig").read()
    entries, excluded = extract(source)
    final, chains, skipped = resolve_chain(entries)
    snapshots = load_snapshots(args.gimi_snapshots) if args.gimi_snapshots else {}
    trans = history_transitions(snapshots)
    current = current_values(args.pc_hashes) if os.path.isfile(args.pc_hashes) else {}

    by_old = {}
    for e in entries:
        if e["old"] in final:
            by_old.setdefault(e["old"], []).append(e)
    out_entries = []
    counts = Counter()
    for old, group in sorted(by_old.items()):
        new = final[old]
        first = group[0]
        verified = "fix-script"
        history_chars = []
        if trans:
            if history_reaches(trans, old, new):
                verified = "gimi-history"
            elif any(old == a for a in trans):
                history_chars = sorted({c for a in trans if a == old for _, c, *_ in trans[a]})
                verified = "gimi-history-old" if new not in current else "gimi-current"
            elif new in current:
                verified = "gimi-current"
        elif new in current:
            verified = "gimi-current"
        counts[verified] += 1
        item = {
            "old": old, "new": new, "version": first["version"],
            "character": first["character"], "avatar": first["avatar"],
            "field": first["field"], "verified": verified,
        }
        if len(group) > 1:
            item["stages"] = [{"version": e["version"], "target": e["stageNew"], "character": e["character"]} for e in group]
        if chains[old] and len(chains[old]) > 1:
            item["chain"] = chains[old]
        out_entries.append(item)
    doc = {
        "format": "gibox-hash-history",
        "version": 1,
        "gameVersion": "7.2",
        "tool": "7.2 Fix All Character Mods!",
        "source": {
            "url": "https://gamebanana.com/tools/16433",
            "script": "GIFixVersion72.py",
            "authors": "SilentNightSound, Gustav0, LeoTorreZ and contributors",
            "gimiAssets": "https://github.com/SilentNightSound/GI-Model-Importer-Assets",
            "verifiedAgainst": "PlayerCharacterData/*/hash.json commit history" if trans else "",
        },
        "note": "Old Genshin character MOD INI hash -> final 7.2 hash. The script's stages 4.1, 4.3, 4.4-4.7, 5.4 and 7.2 are "
                "resolved through the whole chain; each old key appears once and targets a final hash that is not an old key, "
                "so applying the table is idempotent. Non-character (enemy/NPC/weapon/skill) mappings are not included.",
        "counts": {"entries": len(out_entries), "verified": dict(counts),
                   "nonCharacterEntries": sum(excluded.values()), "skipped": len(skipped)},
        "entries": out_entries,
    }
    if skipped:
        doc["skipped"] = skipped
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))
        f.write("\n")
    print("%d character mappings -> %s (%d bytes); verified %s; skipped %d; non-character excluded %d" % (
        len(out_entries), args.out, os.path.getsize(args.out), dict(counts), len(skipped), sum(excluded.values())))


if __name__ == "__main__":
    main()
