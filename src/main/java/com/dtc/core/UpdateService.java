package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Software versions (Amit, 2026-10-24): V0, V1, V2 ... installed from the Admin page in one click.
 *
 * A version is ONE package file (.dtcpkg, a zip) made on Amit's PC by the release tool:
 *   manifest.json   product, version, name, notes, created, files [{path, sha256, size}]
 *   manifest.sig    Ed25519 signature of manifest.json (made with his private release key)
 *   design-to-cost.jar, "Design to Cost.html", db/schema.sql, db/migrations/*.sql
 * The server holds only the PUBLIC key, so only a package made with his key is accepted --
 * an Admin password alone cannot make the server run other code.
 *
 * Folder (DTC_APP_DIR, set by the Launcher that runs the server):
 *   releases/V0/..., releases/V1/...   every installed version, kept (switch back any time)
 *   current.txt, previous.txt          the version that runs / ran before
 *   apply.json                         "install this version on the next start" (written here, read by the Launcher)
 *   last-update.json                   what the Launcher did with it (ok / failed + why)
 *   update.log                         one JSON line per event
 *   backups/                           a full database backup taken by the Launcher before each update
 *
 * Steps: upload (check signature + every file's SHA-256, unpack into releases/Vn) -> apply (write
 * apply.json, stop taking requests, exit with code 75) -> the Launcher backs up the database,
 * starts Vn, waits until it answers as Vn, and goes back to the old version (database restored from
 * the backup) when it does not. Data is never kept inside a release folder, so nothing is lost.
 */
public final class UpdateService {
    static final JsonNodeFactory F = JsonNodeFactory.instance;
    public static final int EXIT_CODE = 75;
    static final Pattern VERSION = Pattern.compile("^V\\d{1,4}(\\.\\d{1,4}){0,2}$");
    static final Pattern SAFE_PATH = Pattern.compile("^[A-Za-z0-9 ._()\\-]+(/[A-Za-z0-9 ._()\\-]+)*$");
    static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    static final long MAX_PACKAGE = 600L * 1024 * 1024;
    static final long MAX_MANIFEST = 1024 * 1024;
    static final int MAX_ENTRIES = 2000;
    static final List<String> REQUIRED = List.of("design-to-cost.jar", "Design to Cost.html", "db/schema.sql");

    private static volatile boolean maintenance;

    private final Path appDir;
    private final PublicKey key;
    private final String runningVersion;
    private final Runnable exitHook;

    public UpdateService(Path appDir, PublicKey key, String runningVersion, Runnable exitHook) {
        this.appDir = appDir;
        this.key = key;
        this.runningVersion = runningVersion;
        this.exitHook = exitHook;
    }

    /** From the settings the Launcher gives the server it starts. Without them updates are switched off. */
    public static UpdateService from(Env env) {
        String dir = env.or("DTC_APP_DIR", null);
        boolean launched = "1".equals(env.get("DTC_LAUNCHER"));
        PublicKey k = null;
        try {
            String file = env.or("DTC_RELEASE_PUBKEY", null);
            byte[] pem = null;
            if (file != null) pem = Files.readAllBytes(Path.of(file));
            else try (InputStream in = UpdateService.class.getResourceAsStream("/release-public.pem")) { if (in != null) pem = in.readAllBytes(); }
            if (pem != null) k = publicKey(new String(pem, StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.out.println("Release key not readable: " + e.getMessage());
        }
        String ver = env.or("DTC_VERSION", "dev");
        return new UpdateService(dir != null && launched ? Path.of(dir).toAbsolutePath().normalize() : null, k, ver, () -> System.exit(EXIT_CODE));
    }

    public static PublicKey publicKey(String pem) throws Exception {
        String b64 = pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(b64)));
    }

    public static boolean maintenance() { return maintenance; }

    public boolean enabled() { return appDir != null; }

    // ------------------------------------------------------------------ small helpers
    private Path releases() { return appDir.resolve("releases"); }

    private static String read(Path p) {
        try { return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8).trim() : ""; } catch (IOException e) { return ""; }
    }

    private static JsonNode readJson(Path p) {
        try { return Files.isRegularFile(p) ? Json.parse(Files.readString(p, StandardCharsets.UTF_8)) : null; } catch (Exception e) { return null; }
    }

    private static void writeAtomic(Path p, String text) throws IOException {
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private void event(String name, String version, String by, String detail) {
        try {
            ObjectNode o = F.objectNode();
            o.put("at", Instant.now().toString());
            o.put("event", name);
            if (version != null) o.put("version", version);
            if (by != null) o.put("by", by);
            if (detail != null) o.put("detail", detail);
            Files.writeString(appDir.resolve("update.log"), Json.MAPPER.writeValueAsString(o) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignore) {
            // the log is a convenience, never a reason to refuse an update
        }
    }

    /** V10 > V2, V1.2 > V1.1, V1 == V1.0 */
    static int compare(String a, String b) {
        String[] x = a.substring(1).split("\\."), y = b.substring(1).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i]) : 0, q = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static String txt(JsonNode n, String field) {
        return n == null ? "" : n.path(field).asText("");
    }

    private static String who(AuthUser me) {
        String d = me.claims().path("displayName").asText("");
        return d.isEmpty() ? me.claims().path("loginId").asText("") : d;
    }

    private void requireAdmin(AuthUser me) {
        if (me == null || !me.isAdmin()) throw new ApiError(403, "Only an Administrator can change the software version.", "permission");
    }

    private void requireEnabled() {
        if (appDir == null) throw new ApiError(409, "This server was not started by the Design to Cost Launcher, so it cannot update itself. "
                + "Install the Launcher (see the update guide) and start it from there.", "updates-off");
    }

    String currentVersion() {
        String v = appDir == null ? "" : read(appDir.resolve("current.txt"));
        return v.isEmpty() ? runningVersion : v;
    }

    // ------------------------------------------------------------------ GET /api/system/version (open: the Launcher asks it)
    public ObjectNode version() {
        ObjectNode o = F.objectNode();
        o.put("version", runningVersion);
        o.put("updating", maintenance);
        return o;
    }

    // ------------------------------------------------------------------ GET /api/system/update/status
    public ObjectNode status(AuthUser me) throws IOException {
        requireAdmin(me);
        ObjectNode o = F.objectNode();
        o.put("enabled", enabled());
        o.put("version", runningVersion);
        o.put("maintenance", maintenance);
        if (!enabled()) {
            o.put("message", "Updates are switched off: this server was not started by the Design to Cost Launcher.");
            return o;
        }
        String cur = currentVersion(), prev = read(appDir.resolve("previous.txt"));
        o.put("current", cur);
        o.put("previous", prev);
        ArrayNode inst = o.putArray("installed");
        List<ObjectNode> list = new ArrayList<>();
        if (Files.isDirectory(releases())) try (Stream<Path> s = Files.list(releases())) {
            for (Path d : (Iterable<Path>) s::iterator) {
                String name = d.getFileName().toString();
                if (!VERSION.matcher(name).matches() || !Files.isRegularFile(d.resolve("manifest.json"))) continue;
                JsonNode m = readJson(d.resolve("manifest.json"));
                if (m == null) continue;
                ObjectNode r = F.objectNode();
                r.put("version", name);
                r.put("name", txt(m, "name"));
                r.put("notes", txt(m, "notes"));
                r.put("created", txt(m, "created"));
                r.put("current", name.equals(cur));
                r.put("previous", name.equals(prev));
                ArrayNode comps = r.putArray("components");
                boolean hasPage = false, hasJar = false, hasDb = false;
                if (m.get("files") != null) for (JsonNode f : m.get("files")) {
                    String p = txt(f, "path");
                    if (p.endsWith(".html")) hasPage = true; else if (p.endsWith(".jar")) hasJar = true; else if (p.startsWith("db/")) hasDb = true;
                }
                // always in the order a person reads them: page, backend, database
                if (hasPage) comps.add("Page");
                if (hasJar) comps.add("Backend");
                if (hasDb) comps.add("Database");
                r.put("size", Files.size(d.resolve("design-to-cost.jar")) + Files.size(d.resolve("Design to Cost.html")));
                list.add(r);
            }
        }
        list.sort((a, b) -> compare(b.get("version").asText(), a.get("version").asText()));
        list.forEach(inst::add);
        JsonNode pend = readJson(appDir.resolve("apply.json"));
        if (pend != null) o.set("pending", pend);
        JsonNode last = readJson(appDir.resolve("last-update.json"));
        if (last != null) o.set("lastUpdate", last);
        ArrayNode hist = o.putArray("history");
        Path log = appDir.resolve("update.log");
        if (Files.isRegularFile(log)) {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            for (int i = Math.max(0, lines.size() - 40); i < lines.size(); i++) {
                JsonNode e = null;
                try { e = Json.parse(lines.get(i)); } catch (Exception ignore) { /* a damaged line is skipped */ }
                if (e != null) hist.add(e);
            }
        }
        ArrayNode bk = o.putArray("backups");
        Path bdir = appDir.resolve("backups");
        if (Files.isDirectory(bdir)) try (Stream<Path> s = Files.list(bdir)) {
            List<String> names = new ArrayList<>();
            s.forEach(p -> names.add(p.getFileName().toString()));
            names.sort(null);
            for (int i = Math.max(0, names.size() - 10); i < names.size(); i++) bk.add(names.get(i));
        }
        return o;
    }

    // ------------------------------------------------------------------ POST /api/system/update/upload (the file is the request body)
    public ObjectNode upload(AuthUser me, String fileName, InputStream in) throws Exception {
        requireAdmin(me);
        requireEnabled();
        if (key == null) throw new ApiError(500, "This server has no release key, so it cannot check a version package. Nothing was installed.");
        if (maintenance) throw new ApiError(409, "An update is starting -- please wait.");
        Path inbox = appDir.resolve("inbox");
        Files.createDirectories(inbox);
        Files.createDirectories(releases());
        Path tmp = inbox.resolve("upload-" + System.currentTimeMillis() + ".tmp");
        String by = who(me);
        try {
            long n = 0;
            try (OutputStream out = Files.newOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) {
                    n += r;
                    if (n > MAX_PACKAGE) throw new ApiError(413, "That file is too big to be a version package.");
                    out.write(buf, 0, r);
                }
            }
            if (n == 0) throw new ApiError(400, "The file is empty. Nothing was installed.");
            ObjectNode res = install(tmp, by);
            event("uploaded", res.get("version").asText(), by, String.valueOf(fileName));
            return res;
        } catch (ApiError e) {
            event("upload-refused", null, by, e.getMessage());
            throw e;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private ObjectNode install(Path pkg, String by) throws Exception {
        try (ZipFile zf = new ZipFile(pkg.toFile())) {
            Map<String, ZipEntry> entries = new HashMap<>();
            var en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (entries.size() >= MAX_ENTRIES) throw bad("The package has too many files.");
                if (name.contains("..") || name.startsWith("/") || name.contains("\\") || !SAFE_PATH.matcher(name).matches()) throw bad("The package has a file name that is not allowed (" + name + ").");
                entries.put(name, e);
            }
            ZipEntry me = entries.get("manifest.json"), se = entries.get("manifest.sig");
            if (me == null || se == null) throw bad("This is not a Design to Cost version package (manifest or signature missing).");
            if (me.getSize() > MAX_MANIFEST || se.getSize() > 4096) throw bad("The package manifest is too big.");
            byte[] mbytes, sbytes;
            try (InputStream i = zf.getInputStream(me)) { mbytes = i.readNBytes((int) MAX_MANIFEST + 1); }
            try (InputStream i = zf.getInputStream(se)) { sbytes = i.readNBytes(4097); }
            if (mbytes.length > MAX_MANIFEST || sbytes.length > 4096) throw bad("The package manifest is too big.");
            boolean ok;
            try {
                Signature sig = Signature.getInstance("Ed25519");
                sig.initVerify(key);
                sig.update(mbytes);
                ok = sig.verify(Base64.getDecoder().decode(new String(sbytes, StandardCharsets.UTF_8).replaceAll("\\s", "")));
            } catch (Exception ex) {
                ok = false;
            }
            if (!ok) throw bad("The package signature is wrong: it was not made with your release key, or it was changed. Nothing was installed.");
            JsonNode m = Json.parse(new String(mbytes, StandardCharsets.UTF_8));
            if (!"DesignToCost".equals(txt(m, "product"))) throw bad("This package is not for Design to Cost.");
            String version = txt(m, "version");
            if (!VERSION.matcher(version).matches()) throw bad("The package version \"" + version + "\" is not valid (use V1, V2, V1.1 ...).");
            JsonNode files = m.get("files");
            if (files == null || !files.isArray() || files.size() == 0) throw bad("The package lists no files.");
            Set<String> listed = new HashSet<>();
            for (JsonNode f : files) {
                String p = txt(f, "path");
                String h = txt(f, "sha256");
                if (!SAFE_PATH.matcher(p).matches() || p.contains("..") || p.startsWith("manifest.") || !HEX64.matcher(h).matches() || !listed.add(p))
                    throw bad("The package manifest has a wrong entry (" + p + ").");
                if (!entries.containsKey(p)) throw bad("The package is incomplete: " + p + " is missing.");
            }
            for (String name : entries.keySet()) if (!name.equals("manifest.json") && !name.equals("manifest.sig") && !listed.contains(name))
                throw bad("The package has a file the manifest does not list (" + name + ").");
            for (String r : REQUIRED) if (!listed.contains(r)) throw bad("The package is incomplete: " + r + " is missing.");
            String cur = currentVersion();
            String req = txt(m, "requires");
            if (!req.isEmpty() && VERSION.matcher(req).matches() && VERSION.matcher(cur).matches() && compare(cur, req) < 0)
                throw new ApiError(409, "This version needs " + req + " or newer to be installed first (this server runs " + cur + ").");
            Path finalDir = releases().resolve(version);
            if (Files.exists(finalDir)) throw new ApiError(409, version + " is already installed. Use its \"Switch to this version\" button instead.");
            Path part = releases().resolve(version + ".partial");
            deleteTree(part);
            Files.createDirectories(part);
            long total = 0;
            try {
                for (JsonNode f : files) {
                    String p = f.get("path").asText();
                    Path target = part.resolve(p).normalize();
                    if (!target.startsWith(part)) throw bad("A file path in the package is not allowed.");
                    Files.createDirectories(target.getParent());
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    long size = 0;
                    try (InputStream i = zf.getInputStream(entries.get(p)); OutputStream o = Files.newOutputStream(target)) {
                        byte[] buf = new byte[1 << 16];
                        for (int r; (r = i.read(buf)) > 0; ) { md.update(buf, 0, r); o.write(buf, 0, r); size += r; }
                    }
                    String hex = hex(md.digest());
                    if (!hex.equals(f.get("sha256").asText()) || (f.has("size") && f.get("size").asLong() != size))
                        throw bad("The file " + p + " is damaged (its check number does not match). Download the package again. Nothing was installed.");
                    total += size;
                }
                Files.write(part.resolve("manifest.json"), mbytes);       // written last: a release without it is not complete
                Files.move(part, finalDir, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception ex) {
                deleteTree(part);
                throw ex;
            }
            ObjectNode o = F.objectNode();
            o.put("ok", true);
            o.put("version", version);
            o.put("name", txt(m, "name"));
            o.put("notes", txt(m, "notes"));
            o.put("created", txt(m, "created"));
            o.put("files", files.size());
            o.put("bytes", total);
            ArrayNode mig = o.putArray("migrations");
            for (String p : listed) if (p.startsWith("db/migrations/")) mig.add(p.substring("db/migrations/".length()));
            o.put("signature", "ok");
            return o;
        } catch (java.util.zip.ZipException ze) {
            throw bad("That file is not a Design to Cost version package (not a valid package file).");
        }
    }

    private static ApiError bad(String m) { return new ApiError(400, m); }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : (Iterable<Path>) s.sorted(java.util.Comparator.reverseOrder())::iterator) Files.deleteIfExists(x);
        }
    }

    // ------------------------------------------------------------------ POST /api/system/update/apply { version }
    public ObjectNode apply(AuthUser me, JsonNode b) throws IOException {
        requireAdmin(me);
        requireEnabled();
        String v = txt(b, "version");
        if (!VERSION.matcher(v).matches()) throw new ApiError(400, "Choose the version to install.");
        if (!Files.isRegularFile(releases().resolve(v).resolve("manifest.json")) || !Files.isRegularFile(releases().resolve(v).resolve("design-to-cost.jar")))
            throw new ApiError(404, v + " is not installed on this server. Upload its package first.");
        String cur = currentVersion();
        if (v.equals(cur)) throw new ApiError(409, v + " is already the running version.");
        if (Files.exists(appDir.resolve("apply.json")) || maintenance) throw new ApiError(409, "An update is already waiting to start.");
        String by = who(me);
        ObjectNode a = F.objectNode();
        a.put("version", v);
        a.put("from", cur);
        a.put("requestedBy", by);
        a.put("requestedAt", Instant.now().toString());
        a.put("restoreDbOnFail", true);
        writeAtomic(appDir.resolve("apply.json"), Json.MAPPER.writeValueAsString(a));
        event("apply-requested", v, by, "from " + cur);
        maintenance = true;                       // from now on every other request is answered "being updated"
        Thread t = new Thread(() -> {
            try { Thread.sleep(2500); } catch (InterruptedException ignore) { /* go on */ }
            exitHook.run();
        }, "dtc-update-exit");
        t.setDaemon(true);
        t.start();
        ObjectNode o = F.objectNode();
        o.put("ok", true);
        o.put("version", v);
        o.put("from", cur);
        o.put("message", "The server restarts as " + v + " in about a minute. A full database backup is taken first.");
        return o;
    }

    /** Test helper: the data of a package from memory. */
    public ObjectNode uploadBytes(AuthUser me, String name, byte[] data) throws Exception {
        return upload(me, name, new ByteArrayInputStream(data));
    }
}
