package com.gibox.tool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** App-side INI extraction followed by a game-side press without access to the source. */
public final class KeyboardCacheTest {
    private static void routing() {
        KeyBinds.KeySet reordered = KeyBinds.extractFromTexts(Collections.singletonList(
            "[KeyDress]\nkey=VK_NUMPAD9\ntype=cycle\n$x=0,1\n"), null, null);
        ModelManifest manifest = new ModelManifest();
        ModelManifest.Key key = new ModelManifest.Key(); key.file=1; key.type="cycle"; key.section="KeyDress";
        key.binds.add("VK_NUMPAD9"); manifest.keys.add(key);
        KeyBinds.linkRuntimeKeys(reordered, manifest);
        KeyBinds.TriggerResult sent=KeyBinds.trigger(reordered,"NUM9",0,null,null,null,null,new HashMap<>(),new HashSet<>(),true);
        if(sent.logicActions.size()!=1 || sent.logicActions.get(0).file!=1 || !sent.modelUpdates.isEmpty())throw new AssertionError("include order");
        ModelManifest.Key otherKey = new ModelManifest.Key(); otherKey.file=2; otherKey.section="KeyDress";
        manifest.keys.add(otherKey);
        KeyBinds.Entry old = reordered.entries.get(0);old.file=0;old.hasLogicKey=false;
        KeyBinds.linkRuntimeKeys(reordered, manifest);
        if(old.hasLogicKey)throw new AssertionError("ambiguous files must not be guessed");
        KeyBinds.KeySet set = KeyBinds.extractFromTexts(Collections.singletonList(
                "[KeyCycle]\nkey=A\nback=B\ntype=cycle\n$x=0,1,2\n"
                + "[KeyLocal]\nkey=A\n$y=1\n[KeyHold]\nkey=H\ntype=hold\n$x=2\n"), null,
                Collections.singletonMap("$x", 0));
        KeyBinds.Entry cycle = set.entries.get(0);
        cycle.hasLogicKey = set.entries.get(2).hasLogicKey = true;
        set.entries.add(cycle); // duplicate cache row
        Set<String> holds = new HashSet<>();
        Map<String, Integer> cursors = new HashMap<>();
        KeyBinds.TriggerResult next = KeyBinds.trigger(set, "A", 0, null, null, null, null, cursors, holds);
        if (next.logicActions.size() != 1 || next.logicActions.get(0).select != -1 || !cursors.isEmpty()
                || !next.modelUpdates.equals(Collections.singletonMap("$y", 1)) || next.rawState.get("$x") != 0)
            throw new AssertionError("runtime cycle mixed with local fallback");
        KeyBinds.TriggerResult back = KeyBinds.trigger(set, "B", 0, null, null, null, null, cursors, holds);
        if (back.logicActions.size() != 1 || !back.logicActions.get(0).back || !back.modelUpdates.isEmpty())
            throw new AssertionError("back pre-applied");
        for (String edge : Arrays.asList("down", "up")) {
            KeyBinds.TriggerResult hold = KeyBinds.trigger(set, "H", 0, null, null, null, null, cursors, holds);
            if (!edge.equals(hold.logicActions.get(0).hold) || !hold.modelUpdates.isEmpty() || !cursors.isEmpty())
                throw new AssertionError("hold " + edge);
        }
        KeyBinds.TriggerResult offline = KeyBinds.trigger(set, "B", 0, null, null, null, null, cursors, holds, false);
        if (!offline.logicActions.isEmpty() || offline.modelUpdates.get("$x") != 2) throw new AssertionError("offline");
        set.entries.get(1).hasLogicKey = true;
        KeyBinds.TriggerResult shared = KeyBinds.trigger(set, "A", 0, null, null, null, null, cursors, holds);
        if (shared.logicActions.size() != 1 || shared.matchedSections.size() != 2) throw new AssertionError("duplicate native shortcut");
        cycle.presets.clear(); // older manifests lack preset data
        KeyBinds.Entry other = new KeyBinds.Entry();
        other.file = 1;
        other.section = cycle.section;
        other.hasLogicKey = true;
        other.binds.addAll(cycle.binds);
        set.entries.add(other);
        KeyBinds.TriggerResult multi = KeyBinds.trigger(set, "A", 0, null, null, null, null, cursors, holds);
        if (multi.logicActions.size() != 2 || multi.logicActions.get(1).file != 1) throw new AssertionError("file scope");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("keyboard-cache");
        Path model = Files.createDirectory(root.resolve("model"));
        Path ini = root.resolve("mod.ini");
        try {
            Files.write(ini, "[Constants]\nglobal $x = 0\n[KeyNext]\nkey = CTRL A\ntype = cycle\n$x = 0,1\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!KeyBinds.load(model.toFile(), root.toFile()).hasKeyboardKeys()) throw new AssertionError("INI");
            KeyBinds.KeySet keys = KeyBinds.load(model.toFile(), null);
            if (!keys.match("A", 0).isEmpty()) throw new AssertionError("modifier");
            KeyBinds.TriggerResult result = KeyBinds.trigger(keys, "A", KeyBinds.MOD_CTRL, keys.defaults,
                    null, Collections.singletonMap("$x", Arrays.asList(0, 1)), keys.defaults, new HashMap<>(), new HashSet<>());
            if (!Integer.valueOf(1).equals(result.modelUpdates.get("$x"))) throw new AssertionError(result.summary);
            routing();
            System.out.println("Keyboard INI cache: PASS");
        } finally {
            Files.deleteIfExists(model.resolve(KeyBinds.FILE));
            Files.deleteIfExists(ini);
            Files.delete(model);
            Files.delete(root);
        }
    }
}
