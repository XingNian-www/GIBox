package com.gibox.tool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** App-side INI extraction followed by a game-side press without access to the source. */
public final class KeyboardCacheTest {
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
            System.out.println("Keyboard INI cache: PASS");
        } finally {
            Files.deleteIfExists(model.resolve(KeyBinds.FILE));
            Files.deleteIfExists(ini);
            Files.delete(model);
            Files.delete(root);
        }
    }
}
