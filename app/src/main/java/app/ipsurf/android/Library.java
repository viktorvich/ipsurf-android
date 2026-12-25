package app.ipsurf.android;

import android.content.Context;
import android.security.keystore.*;
import android.util.AtomicFile;
import org.json.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;

// Single writer, on the Activity thread. Profile files, management receipts and
// navigation state are committed together. A lost Keystore entry fails closed.
final class Library {
    private static final String ALIAS = "ipsurf.library.v1";
    final File base;
    private final File cache;
    private final AtomicFile file;
    private final SecretKey key;
    private JSONObject data;
    private byte[] committed;

    Library(Context context) throws Exception {
        base = context.getNoBackupFilesDir();
        cache = context.getCacheDir();
        file = new AtomicFile(new File(base, "library.v1"));
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS) && !file.getBaseFile().exists()) {
            KeyGenerator gen = KeyGenerator.getInstance("AES","AndroidKeyStore");
            gen.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build());
            gen.generateKey();
        }
        key = (SecretKey)Objects.requireNonNull(store.getKey(ALIAS, null));
        if (file.getBaseFile().exists()) {
            byte[] box = file.readFully();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128,box,0,12));
            committed = cipher.doFinal(box,12,box.length-12);
            data = new JSONObject(new String(committed,StandardCharsets.UTF_8));
            data.getJSONObject("profiles");
        } else {
            data = Core.object("profiles",new JSONObject());
        }
        String before = data.toString();
        migrate();
        if (!data.toString().equals(before) || committed == null) save();
    }

    void save() {
        FileOutputStream out = null;
        try {
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key);
            byte[] box = cipher.doFinal(bytes);
            out = file.startWrite();
            out.write(cipher.getIV());
            out.write(box);
            file.finishWrite(out);
            committed = bytes;
        } catch (Exception failure) {
            if (out != null) file.failWrite(out);
            try { if (committed != null) data = new JSONObject(new String(committed, StandardCharsets.UTF_8)); }
            catch (JSONException impossible) { throw new AssertionError(impossible); }
            throw new IllegalStateException("Не удалось сохранить профиль");
        }
    }

    /* Profiles are browsers (their own site data, tabs, bookmarks, history and clock), each with the server it
     * goes out through; servers are the person's own (installed or added by key) and those of subscriptions. One
     * profile, «Напрямую», always exists and has no server: the device's own way.
     *   profiles: {id: {name, server, account, pass, tabs, marks, history, partition, search, selected}}
     *   servers:  {id: {name, key, admin?, next?, source?, gone?}}  (key = ipbrowser:// with the proven exit)
     *   sources:  {id: {name, url, interval, updated, error?}}       (subscriptions)
     * Version 1 kept the server inside its profile: it moves out once, under the same id. */
    static final String DIRECT = "direct";

    private void migrate() throws JSONException {
        if (!data.has("servers")) {
            var servers = new JSONObject();
            for (Iterator<String> it = all().keys(); it.hasNext();) {
                String id = it.next();
                var p = all().getJSONObject(id);
                var server = new JSONObject().put("name", p.optString("name")).put("key", p.optString("key"));
                for (String k : new String[]{"admin", "next"}) if (p.has(k)) server.put(k, p.remove(k));
                p.remove("key");
                p.put("server", id);
                servers.put(id, server);
            }
            data.put("servers", servers);
        }
        if (!data.has("sources")) data.put("sources", new JSONObject());
        if (directId() == null) {
            all().put(UUID.randomUUID().toString(), new JSONObject().put("name", "Напрямую").put("server", DIRECT)
                    .put("account", UUID.randomUUID().toString()).put("pass", UUID.randomUUID().toString())
                    .put("tabs", new JSONArray().put("")).put("marks", new JSONArray()).put("history", new JSONArray()));
        }
    }

    JSONObject all() { return data.optJSONObject("profiles"); }
    JSONObject servers() { return data.optJSONObject("servers"); }
    JSONObject sources() { return data.optJSONObject("sources"); }
    String id() { return data.optString("active",""); }
    JSONObject current() { return all().optJSONObject(id()); }
    String title() { return current() == null ? "Серверы" : current().optString("name"); }
    String directId() {
        for (Iterator<String> it = all().keys(); it.hasNext();) {
            String id = it.next();
            if (DIRECT.equals(all().optJSONObject(id).optString("server"))) return id;
        }
        return null;
    }
    boolean direct(String profile) { var p = all().optJSONObject(profile); return p != null && DIRECT.equals(p.optString("server")); }
    /** A profile other than «Напрямую» exists: without one the start page welcomes the person. */
    boolean anyServer() { for (Iterator<String> it = all().keys(); it.hasNext();) if (!direct(it.next())) return true; return false; }
    String serverId() { return current() == null ? null : current().optString("server"); }
    JSONObject server() { String s = serverId(); return s == null ? null : servers().optJSONObject(s); }
    String serverName() { var s = server(); return s == null ? "" : s.optString("name"); }
    Profile profile() {
        if (current() == null) return null;
        if (DIRECT.equals(serverId())) return Profile.DIRECT;
        var s = server();
        return s == null ? null : access(s);
    }
    static Profile access(JSONObject server) { return Profile.parseServer(server.optString("key")); }
    static void put(JSONObject obj, String k, Object v) {
        try { obj.put(k,v); } catch (JSONException e) { throw new IllegalArgumentException(); }
    }
    void update(String k,Object v) { put(current(),k,v); save(); }
    void select(String id) { Profile.require(all().has(id)); put(data,"active",id); save(); }
    /** The person's own server (installed or added by key) at this address. */
    String find(String host) {
        for (Iterator<String> it = servers().keys(); it.hasNext();) {
            String id = it.next();
            var s = servers().optJSONObject(id);
            if (!s.has("source") && access(s).host().equals(host)) return id;
        }
        return null;
    }
    /** Profiles going out through this server. */
    List<String> users(String server) {
        var list = new ArrayList<String>();
        for (Iterator<String> it = all().keys(); it.hasNext();) {
            String id = it.next();
            if (server.equals(all().optJSONObject(id).optString("server"))) list.add(id);
        }
        return list;
    }
    String addServer(Profile profile, String name, JSONObject admin) throws Exception {
        String id = UUID.randomUUID().toString();
        Profile.require(!profile.direct());
        var entry = new JSONObject().put("name", name).put("key", profile.key(name));
        if (admin != null) entry.put("admin", admin);
        servers().put(id, entry);
        save();
        return id;
    }
    /** A new profile (its own browser) going out through this server; it becomes the active one. */
    String newProfile(String name, String server) throws Exception {
        Profile.require(!DIRECT.equals(server) && servers().has(server));
        String id = UUID.randomUUID().toString();
        all().put(id, new JSONObject().put("name", name).put("server", server)
                .put("account", UUID.randomUUID().toString()).put("pass", UUID.randomUUID().toString())
                .put("tabs", new JSONArray().put("")).put("marks", new JSONArray()).put("history", new JSONArray()));
        select(id);
        return id;
    }
    void add(Profile profile, String name, JSONObject admin) throws Exception { newProfile(name, addServer(profile, name, admin)); }
    /** The profile goes out through another server from now on; its site data, tabs and bookmarks stay. */
    void assign(String profile, String server) {
        Profile.require(all().has(profile) && !DIRECT.equals(server) && servers().has(server) && !direct(profile));
        var entry = all().optJSONObject(profile);
        // A profile still called after its server (never renamed by the person) takes the new server's name.
        var before = servers().optJSONObject(entry.optString("server"));
        if (before != null && entry.optString("name").equals(before.optString("name")))
            put(entry, "name", servers().optJSONObject(server).optString("name"));
        put(entry, "server", server);
        put(data, "active", profile);
        save();
    }
    /** The same server with a new access (a reinstalled VPS, a key from its owner): every profile through it keeps
     *  its name, tabs, bookmarks, history, logins and website data; only the connection changes (as on iPhone).
     *  A management key stays only for that same host. Returns the management entry it replaced, if any. */
    JSONObject replace(String id, Profile profile, JSONObject admin) {
        var entry = servers().optJSONObject(id);
        Profile.require(entry != null && access(entry).host().equals(profile.host()));
        JSONObject before = entry.optJSONObject("admin");
        put(entry, "key", profile.key(entry.optString("name")));
        entry.remove("next");
        if (admin != null) put(entry, "admin", admin);
        save();
        return admin != null ? before : null;
    }
    /** A new access to the same server waits beside the saved one until it reached its exit (Route tries
     *  it first): an access that does not work never takes the place of one that does. */
    void propose(String id, Profile profile) {
        var entry = servers().optJSONObject(id);
        Profile.require(entry != null && access(entry).host().equals(profile.host()));
        put(entry, "next", profile.key(entry.optString("name")));
        save();
    }
    Profile next() {
        var entry = server();
        if (entry == null || !entry.has("next") || DIRECT.equals(serverId())) return null;
        try { return Profile.parseServer(entry.optString("next")); }
        catch (IllegalArgumentException invalid) { return null; } // keep the saved access
    }
    /** The tried access reached its exit: it is the server's access from now on. */
    void promote(String id) {
        var entry = servers().optJSONObject(id);
        if (entry == null || !entry.has("next")) return;
        Profile.parseServer(entry.optString("next"));
        put(entry, "key", entry.optString("next"));
        entry.remove("next");
        save();
    }
    /** The tried access did not reach its exit: the saved one stays. */
    void reject(String id) {
        var entry = servers().optJSONObject(id);
        if (entry == null || entry.remove("next") == null) return;
        save();
    }
    /** The exit the access in use reached is the server's from now on (the person accepted it, or chose a server of
     *  a subscription knowing that the address sites see would change). */
    void settle(String server, String access) {
        var entry = servers().optJSONObject(server);
        if (entry == null) return;
        Profile.parseServer(access);
        put(entry, "key", access);
        entry.remove("next");
        save();
    }
    /** A server of a subscription takes its first proven exit itself: the person chose it after being told that the
     *  address and the country sites see change. A later change of that exit still asks. */
    boolean trusted(String server) { var s = servers().optJSONObject(server); return s != null && s.has("source"); }

    /** A server's key with the subscription's new links and the exit it already had. */
    static String relinked(String key, Kit.Choice choice) {
        return Profile.checked(Profile.parseServer(key).exit(), choice.links()).key(choice.name());
    }

    /** A subscription and its servers: new ones are added, those it no longer has go unless a profile uses them,
     *  the rest keep their id and proven exit while their links stay the same. Returns the source's id. */
    String source(String id, String name, String url, long interval, List<Kit.Choice> list) throws Exception {
        // Reject an incomplete refresh before mutating any subscription or saved access.
        Profile.require(!list.isEmpty());
        for (var c : list) Profile.checked("", c.links());
        var old = id == null ? null : sources().optJSONObject(id);
        if (id == null) id = UUID.randomUUID().toString();
        // A refresh keeps the name the person sees (or gave); a new subscription without a title of its own gets the
        // host's name, numbered when another subscription already has it (several from one family server).
        if (old != null) name = old.optString("name", name);
        else {
            var taken = new HashSet<String>();
            for (var it = sources().keys(); it.hasNext();) taken.add(sources().optJSONObject(it.next()).optString("name"));
            String base = name;
            for (int n = 2; taken.contains(name); n++) name = base + " " + n;
        }
        sources().put(id, new JSONObject().put("name", name).put("url", url).put("interval", interval)
                .put("updated", System.currentTimeMillis()));
        var kept = new HashMap<String,String>(); // name|host -> server id
        for (String sid : sourceServers(id)) {
            var s = servers().optJSONObject(sid);
            kept.put(s.optString("name") + "|" + access(s).host(), sid);
        }
        var seen = new HashSet<String>();
        for (var c : list) {
            String sid = kept.get(c.name() + "|" + c.host());
            if (sid == null || seen.contains(sid)) {
                sid = UUID.randomUUID().toString();
                servers().put(sid, new JSONObject().put("name", c.name()).put("key", new Profile("", c.links()).key(c.name()))
                        .put("source", id));
            } else {
                var s = servers().getJSONObject(sid);
                // New links for the same server (a rotated key): the exit the person accepted stays, so a provider
                // that also moved the exit is asked about it again (regression test).
                if (!Arrays.equals(access(s).links(), c.links())) s.put("key", relinked(s.optString("key"), c));
                s.remove("gone");
            }
            seen.add(sid);
        }
        for (String sid : kept.values()) {
            if (seen.contains(sid)) continue;
            if (users(sid).isEmpty()) servers().remove(sid);
            else servers().getJSONObject(sid).put("gone", true);
        }
        save();
        return id;
    }
    void sourceFailed(String id, String error) {
        var s = sources().optJSONObject(id);
        if (s == null) return;
        put(s, "error", error);
        put(s, "tried", System.currentTimeMillis());
        save();
    }
    /** Servers of a subscription, in its order. */
    List<String> sourceServers(String source) {
        var list = new ArrayList<String>();
        for (Iterator<String> it = servers().keys(); it.hasNext();) {
            String sid = it.next();
            if (source.equals(servers().optJSONObject(sid).optString("source"))) list.add(sid);
        }
        return list;
    }
    /** Servers of no subscription: installed or added by key. */
    List<String> ownServers() {
        var list = new ArrayList<String>();
        for (Iterator<String> it = servers().keys(); it.hasNext();) {
            String sid = it.next();
            if (!servers().optJSONObject(sid).has("source")) list.add(sid);
        }
        return list;
    }
    void removeSource(String id) {
        for (String sid : sourceServers(id)) {
            if (users(sid).isEmpty()) servers().remove(sid);
            else put(servers().optJSONObject(sid), "gone", true);
        }
        sources().remove(id);
        save();
    }
    /** A server no profile uses; returns its management entry (its device key goes with it). */
    JSONObject removeServer(String id) {
        Profile.require(users(id).isEmpty());
        var s = (JSONObject) servers().remove(id);
        save();
        return s == null ? null : s.optJSONObject("admin");
    }
    void renameServer(String id, String name) {
        var s = servers().optJSONObject(id);
        Profile.require(s != null);
        put(s, "name", name);
        save();
    }
    Core.Credentials account(String id) {
        var p = all().optJSONObject(id);
        return new Core.Credentials(p.optString("account"),p.optString("pass"));
    }
    File directory() { return new File(base,"web-" + UUID.fromString(id())); }
    /** Deletes the active profile (never «Напрямую»). Its own server goes with it when no other profile uses it, as
     *  before servers were shared; returns that server's management entry then. The next profile with a server
     *  becomes active, else none (the welcome page): «Напрямую» is never chosen for the person. */
    JSONObject remove() {
        String id = id();
        Profile.require(!direct(id));
        String server = all().optJSONObject(id).optString("server");
        all().remove(id);
        JSONObject admin = null;
        var s = servers().optJSONObject(server);
        if (s != null && !s.has("source") && users(server).isEmpty()) { servers().remove(server); admin = s.optJSONObject("admin"); }
        String next = "";
        for (Iterator<String> it = all().keys(); it.hasNext();) { String p = it.next(); if (!direct(p)) { next = p; break; } }
        put(data,"active",next);
        save();
        return admin;
    }
    void clearWeb() {
        // Never ask Gecko to reuse a live or previously deleted directory.
        update("partition",UUID.randomUUID().toString());
    }
    File partition() { return new File(directory(), UUID.fromString(current().optString("partition",id())).toString()); }
    void collect() throws IOException {
        // Called only during a fresh process start, before Gecko opens any profile.
        Set<String> live = new HashSet<>();
        all().keys().forEachRemaining(id -> live.add(all().optJSONObject(id).optString("partition",id)));
        // Gecko keeps the disk cache in cacheDir/<profile leaf>/cache2 on Android.
        for (File dir : Objects.requireNonNull(cache.listFiles())) {
            if (dir.getName().matches("[0-9a-f-]{36}") && !live.contains(dir.getName())) erase(dir);
        }
        for (File root : Objects.requireNonNull(base.listFiles())) {
            if (!root.getName().matches("web-[0-9a-f-]{36}")) continue;
            String id = root.getName().substring(4);
            var entry = all().optJSONObject(id);
            if (entry == null) erase(root);
            else for (File dir : Objects.requireNonNull(root.listFiles())) {
                if (!dir.getName().equals(entry.optString("partition",id))) erase(dir);
            }
        }
    }
    static void erase(File path) throws IOException {
        if (!java.nio.file.Files.isSymbolicLink(path.toPath()) && path.isDirectory())
            for (File child : Objects.requireNonNull(path.listFiles())) erase(child);
        java.nio.file.Files.deleteIfExists(path.toPath());
    }
}
