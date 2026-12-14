package com.gibox.tool;

import java.io.File;
import java.util.*;

/**
 * The index-buffer hashes this device's game uploads, tied to the mesh that showed them: the map shipped with the App
 * (GIBox/device-hashes.json) and this device's own captures (GIBox/hash-map.json). A capture overrides the renderer
 * for the same avatar. Different avatars can share an IB hash, and each can use it after that avatar is selected.
 */
public final class DeviceHashes {
    public static final class Mesh {
        public final String ib, avatar, renderer;
        Mesh(String ib, String avatar, String renderer) { this.ib = ib; this.avatar = avatar; this.renderer = renderer; }
    }
    private final Map<String, List<Mesh>> byIb = new HashMap<>();
    private final Map<String, Set<Integer>> pcOwners = new HashMap<>();
    private final Map<String, Set<String>> pcOutfits = new HashMap<>();
    Set<String> pcOutfits(String ib){return pcOutfits.getOrDefault(ib,Collections.emptySet());}
    /** Hashes of meshes no character owns that a texture mod can still find in the scene (1.0.3): an NPC's or a
     *  monster's (an owner in the table) or the glider's (Flycloak_). */
    private final Set<String> scene = new HashSet<>();

    // Keep just the fields used in scene lookups, not the full device JSON and index ranges.
    static final class SceneMesh {
        final Object mesh, renderer, vertices, bones, bindposeCrc32;
        final boolean loginDoor;
        final int submeshes;
        SceneMesh(Map<String,Object> m) {
            mesh=m.get("mesh"); renderer=m.get("renderer"); vertices=m.get("vertices");
            bones=m.get("bones"); bindposeCrc32=m.get("bindposeCrc32");
            loginDoor=SceneModels.loginDoor(m);
            Object ranges=m.get("submeshes"); submeshes=ranges instanceof List?((List<?>)ranges).size():0;
        }
    }
    private final Map<String,SceneMesh> sceneMeshes=new HashMap<>();
    private Exception sceneError;
    SceneMesh sceneMesh(String ib) throws Exception {
        if(sceneError!=null)throw sceneError;
        return sceneMeshes.get(ib);
    }
    private final Map<String,List<String[]>> textures=new HashMap<>();
    private final Map<String, Map<String,String>> byOutfit=new HashMap<>();
    private final Map<Integer, Map<String,String>> byCharacter=new HashMap<>();
    private Outfits indexedOutfits;
    private static String cachedKey,observedDigest; private static DeviceHashes cached;
    /** The batch compiler also checks file contents, even for same-size, timestamp-preserving edits. */
    static synchronized void observe(String digest){
        if(digest.equals(observedDigest))return;
        observedDigest=digest;cachedKey=null;cached=null;
        OfflineSkeletons.invalidate();
        ModTargets.invalidate();
    }
    /** The three files as last read, by path, time and size: the bundled table is ~10 MB (1.0.3), and the character
     *  list, the outfit guess and each conversion ask for it; it is parsed again only when a file changed. */
    public static synchronized DeviceHashes load(File sharedDir) {
        StringBuilder key = new StringBuilder(sharedDir.getAbsolutePath());
        for (String f : new String[]{"device-hashes.json", "hash-map.json", "pc-hashes.json"}) { File x = new File(sharedDir, f); key.append('|').append(x.lastModified()).append(':').append(x.length()); }
        if (key.toString().equals(cachedKey) && cached != null) return cached;
        cached = read(sharedDir); cachedKey = key.toString(); return cached;
    }
    private static DeviceHashes read(File sharedDir) {
        DeviceHashes d = new DeviceHashes();
        for (String f : new String[]{"device-hashes.json", "hash-map.json"}) {   // a capture wins within the same avatar
            File file=new File(sharedDir,f); if(!file.isFile())continue;
            try { Map<String, Object> j = Json.obj(Json.read(file, 64L << 20), f);
                for (Object m : Json.arr(j.get("meshes"), "meshes", 0, 262144)) { Map<String, Object> e = Json.obj(m, "mesh");
                    String sceneIb=String.valueOf(e.get("ib")).toLowerCase(Locale.ROOT);
                    SceneMesh previous=d.sceneMeshes.get(sceneIb);
                    // A partial capture must not replace the login door's complete bind pose.
                    if(!sceneIb.equals("708a8fef")||previous==null||!previous.loginDoor)
                        d.sceneMeshes.put(sceneIb,new SceneMesh(e));
                    if (e.get("ib") instanceof String && !(e.get("avatar") instanceof String && !((String) e.get("avatar")).isEmpty())
                        && ((e.get("owner") instanceof String && !((String) e.get("owner")).isEmpty()) || String.valueOf(e.get("mesh")).startsWith("Flycloak_")))
                        d.scene.add(((String) e.get("ib")).toLowerCase(Locale.ROOT));
                    if (!(e.get("ib") instanceof String) || !(e.get("avatar") instanceof String) || ((String) e.get("avatar")).isEmpty()) continue;
                    String renderer = e.get("renderer") instanceof String ? (String) e.get("renderer") : "", mesh = e.get("mesh") instanceof String ? (String) e.get("mesh") : "";
                    if (renderer.isEmpty()) continue;
                    // The renderer as the game names it: the mesh's spelling when it is the same name (Hat_Off), else as captured.
                    String name = mesh.toLowerCase(Locale.ROOT).equals(renderer.toLowerCase(Locale.ROOT)) ? mesh : renderer;
                    String ib = ((String) e.get("ib")).toLowerCase(Locale.ROOT);
                    d.add(ib, (String) e.get("avatar"), name);
                    if (e.get("avatarAliases") instanceof List) for (Object alias : (List<?>) e.get("avatarAliases"))
                        if (alias instanceof String && !((String) alias).isEmpty()) d.add(ib, (String) alias, name);
                } }
            catch (Exception e) { d.sceneError=e; }
        }
        try { Map<String, Object> j = Json.obj(Json.read(new File(sharedDir, "pc-hashes.json"), 64L << 20), "pc-hashes.json");
            d.indexTextures(j);
            for (Object c : Json.arr(j.get("characters"), "characters", 0, 1024)) { Map<String, Object> ch = Json.obj(c, "character");
                int id = ch.get("avatar") instanceof Number ? ((Number) ch.get("avatar")).intValue() : 0;
                if (ch.get("components") instanceof List) for (Object p : (List<?>) ch.get("components")) { Object ib = p instanceof Map ? ((Map<?, ?>) p).get("ib") : null;
                    if (!(ib instanceof String) || ((String) ib).isEmpty()) continue;
                    String hash=((String)ib).toLowerCase(Locale.ROOT);
                    d.pcOutfits.computeIfAbsent(hash,k->new TreeSet<>()).add(String.valueOf(ch.get("name")));
                    if(id>=10000000&&id<=10001999)d.pcOwners.computeIfAbsent(hash,k->new TreeSet<>()).add(id);
                }
            }
        }
        catch (Exception ignored) {}
        return d;
    }

    /** pc-hashes.json: texture hash -> {IB hash, the draw's first index, role (diffuse / lightmap / normalmap)} of every
     *  PC draw that binds it, for the converter's "this =" texture replacements. Empty when the file is missing. */
    public static Map<String, List<String[]>> pcTextures(File sharedDir) {
        // Arrays are mutable: preserve the public method's caller-owned result.
        Map<String,List<String[]>> result=new HashMap<>();
        for(Map.Entry<String,List<String[]>> entry:load(sharedDir).textures.entrySet()){
            List<String[]> rows=new ArrayList<>(entry.getValue().size());
            for(String[] row:entry.getValue())rows.add(row.clone());
            result.put(entry.getKey(),rows);
        }
        return result;
    }
    private void indexTextures(Map<String,Object> j) {
        Map<String,List<String[]>> out=textures;
        try {
            for (Object c : Json.arr(j.get("characters"), "characters", 0, 1024)) { Map<String, Object> ch = Json.obj(c, "character");
                if (!(ch.get("components") instanceof List)) continue;
                for (Object p : (List<?>) ch.get("components")) { if (!(p instanceof Map)) continue; Map<?, ?> comp = (Map<?, ?>) p;
                    Object ib = comp.get("ib"), idx = comp.get("indexes"), tex = comp.get("textures");
                    if (!(ib instanceof String) || ((String) ib).isEmpty() || !(idx instanceof List) || !(tex instanceof List)) continue;
                    List<?> indexes = (List<?>) idx, textures = (List<?>) tex;
                    for (int k = 0; k < textures.size() && k < indexes.size(); k++) { if (!(textures.get(k) instanceof List) || !(indexes.get(k) instanceof Number)) continue;
                        for (Object pair : (List<?>) textures.get(k)) { if (!(pair instanceof List) || ((List<?>) pair).size() != 2) continue; Object role = ((List<?>) pair).get(0), hash = ((List<?>) pair).get(1);
                            if (!(role instanceof String) || !(hash instanceof String)) continue; String r = ((String) role).toLowerCase(Locale.ROOT);
                            if (!r.equals("diffuse") && !r.equals("lightmap") && !r.equals("normalmap")) continue;
                            out.computeIfAbsent(((String) hash).toLowerCase(Locale.ROOT), x -> new ArrayList<>())
                                .add(new String[]{((String) ib).toLowerCase(Locale.ROOT), Long.toString(((Number) indexes.get(k)).longValue()), r}); } } } } }
        catch (Exception ignored) {}
    }

    private void add(String ib, String avatar, String renderer) {
        String key = avatar.toLowerCase(Locale.ROOT);
        Mesh mesh = new Mesh(ib, key, renderer);
        List<Mesh> previous = byIb.get(ib);
        if (previous == null || (previous.size() == 1 && previous.get(0).avatar.equals(key))) {
            byIb.put(ib, Collections.singletonList(mesh));
            return;
        }
        List<Mesh> owners = new ArrayList<>(previous.size() + 1);
        for (Mesh old : previous) if (!old.avatar.equals(key)) owners.add(old);
        owners.add(mesh);
        byIb.put(ib, owners);
    }

    List<Mesh> meshes(String ib) {
        return byIb.getOrDefault(ib.toLowerCase(Locale.ROOT), Collections.emptyList());
    }

    /** The character a captured avatar prefab is: an outfit the table knows, else the character whose model name is
     *  one of the prefab's words (avatar_boy_pole_alyosha). 0 when none or more than one. */
    public static int character(String avatar) {
        Outfits.Outfit o = Outfits.current().byPrefab(avatar); if (o != null) return o.character;
        String base = avatar.contains("costume") ? avatar.substring(0, avatar.indexOf("costume")) : avatar;
        List<String> words = Arrays.asList(base.split("_")); int found = 0;
        for (Characters.Avatar a : Characters.all()) for (String m : a.model) if (words.contains(m.toLowerCase(Locale.ROOT))) { if (found != 0 && found != a.id) return 0; found = a.id; }
        return found;
    }
    /** Whether a captured prefab is this character's: the outfit's own prefab when one is named, else any of its prefabs. */
    static boolean belongs(String avatar, int id, String outfit) {
        if (outfit != null && !outfit.isEmpty()) return avatar.equals(outfit.toLowerCase(Locale.ROOT));
        return character(avatar) == id;
    }

    /** IB hash -> the renderer it is on, for this character (and outfit, when named). */
    public synchronized Map<String,String> renderers(int id,String outfit) {
        Outfits current=Outfits.current();
        if(indexedOutfits!=current){
            byOutfit.clear();byCharacter.clear();
            Map<String,Integer> characters=new HashMap<>();
            for(List<Mesh> meshes:byIb.values())for(Mesh m:meshes){
                byOutfit.computeIfAbsent(m.avatar,k->new TreeMap<>()).put(m.ib,m.renderer);
                int owner=characters.computeIfAbsent(m.avatar,DeviceHashes::character);
                byCharacter.computeIfAbsent(owner,k->new TreeMap<>()).put(m.ib,m.renderer);
            }
            indexedOutfits=current;
        }
        Map<String,String> result=outfit!=null&&!outfit.isEmpty()?byOutfit.get(outfit.toLowerCase(Locale.ROOT)):byCharacter.get(id);
        return result==null?new TreeMap<>():new TreeMap<>(result);
    }

    /** The characters a mod's hashes name: this device's captures (by the prefab) and the PC database (by AvatarId);
     *  a hash naming more than one character says nothing. Character ID -> the hashes. */
    public Map<Integer, List<String>> characters(Collection<String> hashes) {
        Map<Integer, List<String>> out = new TreeMap<>();
        for (String h : new TreeSet<>(hashes)) {
            Set<Integer> who = new TreeSet<>();
            for (Mesh m : meshes(h)) { int c = character(m.avatar); if (c != 0) who.add(c); }
            Set<Integer> pc = pcOwners.get(h.toLowerCase(Locale.ROOT)); if (pc != null) who.addAll(pc);
            if (who.isEmpty() && scene.contains(h.toLowerCase(Locale.ROOT))) who.add(Characters.SCENE);
            if (who.size() == 1) out.computeIfAbsent(who.iterator().next(), k -> new ArrayList<>()).add(h);
        }
        return out;
    }
}
