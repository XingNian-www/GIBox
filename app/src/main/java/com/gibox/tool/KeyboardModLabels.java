package com.gibox.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Display names only. Model directories remain the keys for selection and input. */
final class KeyboardModLabels {
    private final Map<String,java.util.Set<Integer>> targets = new LinkedHashMap<>();
    private final Map<String,String> titles = new HashMap<>();
    private final Map<String,String> details = new HashMap<>();
    private final Map<String,List<String>> groups = new LinkedHashMap<>();

    void add(String name, ModelManifest model, String alias) {
        String detail = KeyboardPanel.shortName(alias == null || alias.trim().isEmpty() ? name : alias.trim());
        String character = characterName(model, name);
        java.util.Set<Integer> ids = new java.util.LinkedHashSet<>();
        if (model != null) {
            ids.addAll(model.avatarTargets);
            if (model.character() >= 10000000) ids.add(model.character());
        }
        targets.put(name, ids);
        String title = character == null ? detail : character;
        details.put(name, detail);
        groups.computeIfAbsent(title, ignored -> new ArrayList<>()).add(name);
    }

    void finish() {
        for (Map.Entry<String,List<String>> group : groups.entrySet()) {
            List<String> ids = group.getValue();
            Collections.sort(ids);
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                String title = group.getKey();
                if (ids.size() > 1) {
                    title += " " + (i < 20 ? String.valueOf((char)(0x2460 + i)) : "(" + (i + 1) + ")");
                } else {
                    details.remove(id);
                }
                titles.put(id, title);
            }
        }
    }

    // A frame may contain several avatars, effects and UI mods. Never use list order as identity.
    String match(Control.Status state) {
        if (!state.loaded) return "";
        // A preview can draw a different avatar while the world manager retains the party leader.
        // Only an unambiguous indexed skin match can override the world hint.
        if (state.keyboardSkins.size() == 1 && targets.containsKey(state.keyboardSkins.get(0)))
            return state.keyboardSkins.get(0);
        java.util.Set<String> recent = new java.util.LinkedHashSet<>(state.models);
        recent.add(state.model);
        recent.retainAll(targets.keySet());
        if (state.characterId >= 10000000) {
            List<String> matches = new ArrayList<>();
            for (String name : targets.keySet()) if (targets.get(name).contains(state.characterId)) matches.add(name);
            if (matches.size() == 1) return matches.get(0);
            if (!matches.isEmpty()) recent.retainAll(matches);
            else recent.removeIf(name -> !targets.get(name).isEmpty());
        }
        return recent.size() == 1 ? recent.iterator().next() : "";
    }
    String title(String id) { return titles.getOrDefault(id, id); }
    String status(String id) {
        if (id.isEmpty()) return "";
        return details.containsKey(id) ? title(id) + " · " + details.get(id) : "键盘 · " + title(id);
    }
    boolean sameAs(KeyboardModLabels other) {
        return titles.equals(other.titles) && details.equals(other.details);
    }

    private static String characterName(ModelManifest model, String name) {
        if (model != null && model.character() != 0) {
            Characters.Avatar found = Characters.byId(model.character());
            return found == null ? null : found.name;
        }
        if (model != null && model.avatarTargets.size() == 1) {
            Characters.Avatar found = Characters.byId(model.avatarTargets.iterator().next());
            if (found != null) return found.name;
        }
        if (model != null && !model.names.isEmpty()) {
            String resolved = uniqueMatch(model.names, "");
            if (resolved != null) return resolved;
        }
        Map<String,Integer> tokens = new HashMap<>();
        Characters.count(name, 1, tokens);
        return uniqueMatch(tokens.keySet(), name);
    }

    private static String uniqueMatch(java.util.Collection<String> tokens, String name) {
        String found = null;
        for (Characters.Avatar avatar : Characters.all()) {
            boolean match = avatar.name.length() > 1 && name.contains(avatar.name);
            for (String alias : avatar.aliases) {
                if ((name.isEmpty() || alias.length() >= 3) && tokens.contains(alias)) { match = true; break; }
            }
            if (!match) continue;
            if (found != null) return null;
            found = avatar.name;
        }
        return found;
    }
}
