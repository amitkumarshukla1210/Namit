import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Design to Cost Launcher -- runs the server and installs new versions (Amit, 2026-10-24).
 *
 * Start it with:   java Launcher.java <App folder>        (the scheduled task "Design to Cost App" does this at boot)
 *
 * The App folder holds:  releases\V0, releases\V1 ...  current.txt  previous.txt  backups\  logs\  launcher.properties
 *
 *  - It starts  releases\<current>\design-to-cost.jar  and starts it again 10 seconds after it stops.
 *  - The Admin page's "Update now" writes apply.json and stops the server (exit code 75). Then this program:
 *      1. saves a full database backup (pg_dump) -- no backup, no update;
 *      2. starts the new version and waits until it answers /api/system/version as that version;
 *      3. if it does not: stops it, puts the database back from the backup, and starts the old version again.
 *    While this runs nobody can write to the database (the server is down), so the restore loses nothing.
 *  - Data never lives in a release folder (database, attachments, .env stay where they are).
 *
 * Only the JDK is used, so it runs with a plain  java Launcher.java  and needs no build.
 */
public class Launcher {
    static final int EXIT_UPDATE = 75;

    final Path appDir, releases, logs, backups;
    final Properties cfg = new Properties();
    final Map<String, String> pg = new HashMap<>();
    Process child;
    String childVersion = "";

    public static void main(String[] a) throws Exception {
        Path dir = Path.of(a.length > 0 ? a[0] : ".").toAbsolutePath().normalize();
        if (a.length > 1 && a[1].equals("restore")) { System.exit(new Launcher(dir).restoreByHand(a.length > 2 ? a[2] : "")); return; }
        new Launcher(dir).run();
    }

    /**
     * java Launcher.java <AppDir> restore <backup file>   -- puts a database backup back by hand (the same steps the
     * automatic rollback uses). Only with the server stopped. Removes manual-restore-needed.txt so the Launcher goes on.
     */
    int restoreByHand(String name) throws Exception {
        Path f = name.isBlank() ? null : Path.of(name);
        if (f != null && !f.isAbsolute()) f = backups.resolve(name);
        if (f == null || !Files.isRegularFile(f)) {
            System.out.println("Give the backup file, for example:  restore-backup.cmd pre-V2_2026-10-24_1130.backup");
            System.out.println("Backups in " + backups + ":");
            try (var s = Files.list(backups)) { s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".backup")).sorted().forEach(n -> System.out.println("  " + n)); }
            return 2;
        }
        try {
            var r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + get("port", "8080") + "/api/system/version")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() > 0) { System.out.println("The server is running. Stop it first (stop the \"Design to Cost App\" task), then run this again."); return 3; }
        } catch (Exception notRunning) { /* good: nothing answers */ }
        log("restoring the database by hand from " + f.getFileName());
        if (!restore(f)) { System.out.println("The restore FAILED. See logs\\launcher.log. Nothing else was changed."); return 1; }
        Files.deleteIfExists(appDir.resolve("manual-restore-needed.txt"));
        System.out.println("The database is back as in " + f.getFileName() + ". The server starts again by itself within a minute.");
        return 0;
    }

    Launcher(Path dir) throws IOException {
        appDir = dir;
        releases = dir.resolve("releases");
        logs = dir.resolve("logs");
        backups = dir.resolve("backups");
        Files.createDirectories(logs);
        Files.createDirectories(backups);
        Path p = dir.resolve("launcher.properties");
        if (Files.isRegularFile(p)) try (var in = Files.newInputStream(p)) { cfg.load(in); }
        loadPg();
    }

    // ------------------------------------------------------------------ settings
    String get(String k, String d) { String v = cfg.getProperty(k); return v == null || v.isBlank() ? d : v.trim(); }
    int num(String k, int d) { try { return Integer.parseInt(get(k, "")); } catch (NumberFormatException e) { return d; } }

    /** PGHOST, PGPORT, PGDATABASE, PGUSER, PGPASSWORD: from the backend's .env, a Windows variable of the same name wins. */
    void loadPg() throws IOException {
        Path env = Path.of(get("backendDir", ".")).resolve(".env");
        if (Files.isRegularFile(env)) for (String line : Files.readAllLines(env, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || !t.contains("=")) continue;
            String k = t.substring(0, t.indexOf('=')).trim(), v = t.substring(t.indexOf('=') + 1).trim();
            if (v.length() > 1 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) v = v.substring(1, v.length() - 1);
            pg.put(k, v);
        }
        for (String k : new String[]{"PGHOST", "PGPORT", "PGDATABASE", "PGUSER", "PGPASSWORD"}) {
            String v = System.getenv(k);
            if (v != null && !v.isEmpty()) pg.put(k, v);
        }
        pg.putIfAbsent("PGHOST", "localhost");
        pg.putIfAbsent("PGPORT", "5432");
    }

    // ------------------------------------------------------------------ files and logs
    String read(Path p) {
        try { return Files.isRegularFile(p) ? Files.readString(p, StandardCharsets.UTF_8).trim() : ""; } catch (IOException e) { return ""; }
    }

    void write(Path p, String text) throws IOException {
        Path tmp = p.resolveSibling(p.getFileName() + ".tmp");
        Files.writeString(tmp, text, StandardCharsets.UTF_8);
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    void log(String m) {
        String line = "[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "] " + m;
        System.out.println(line);
        try { Files.writeString(logs.resolve("launcher.log"), line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND); } catch (IOException ignore) { /* console only */ }
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : (s == null ? "" : s).toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') { /* skip */ }
            else if (c < 32 || c > 126) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    void event(String name, String version, String detail) {
        try {
            Files.writeString(appDir.resolve("update.log"), "{\"at\":\"" + Instant.now() + "\",\"event\":\"" + esc(name) + "\",\"version\":\"" + esc(version)
                    + "\",\"by\":\"Launcher\",\"detail\":\"" + esc(detail) + "\"}\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignore) { /* the log is a convenience */ }
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(name) + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    String current() {
        String v = read(appDir.resolve("current.txt"));
        if (!v.isEmpty()) return v;
        String best = "";
        try (var s = Files.list(releases)) {
            for (Path d : (Iterable<Path>) s::iterator) {
                String n = d.getFileName().toString();
                if (n.matches("V\\d+(\\.\\d+){0,2}") && Files.isRegularFile(d.resolve("design-to-cost.jar")) && (best.isEmpty() || cmp(n, best) > 0)) best = n;
            }
        } catch (IOException ignore) { /* none */ }
        return best;
    }

    static int cmp(String a, String b) {
        String[] x = a.substring(1).split("\\."), y = b.substring(1).split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i]) : 0, q = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    // ------------------------------------------------------------------ the server process
    void startChild(String version) throws IOException {
        Path rel = releases.resolve(version);
        Path jar = rel.resolve("design-to-cost.jar");
        if (!Files.isRegularFile(jar)) throw new IOException("Version " + version + " has no design-to-cost.jar in " + rel);
        String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>(List.of(java));
        for (String o : get("jvmArgs", "").split("\\s+")) if (!o.isEmpty()) cmd.add(o);
        cmd.addAll(List.of("-jar", jar.toString()));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(appDir.toFile()).redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve("server.log").toFile()));
        Map<String, String> e = pb.environment();
        for (String k : cfg.stringPropertyNames()) if (k.startsWith("env.")) e.put(k.substring(4), cfg.getProperty(k));
        String port = get("port", "8080");
        e.put("DTC_PORT", port);
        e.put("PORT", port);
        e.put("APP_HTML", rel.resolve("Design to Cost.html").toString());
        e.put("DTC_DB_DIR", rel.resolve("db").toString());
        e.put("DTC_APP_DIR", appDir.toString());
        e.put("DTC_LAUNCHER", "1");
        e.put("DTC_VERSION", version);
        if (!get("backendDir", "").isEmpty()) e.put("DTC_BACKEND_DIR", get("backendDir", ""));
        Files.writeString(logs.resolve("server.log"), "\n===== " + Instant.now() + " starting " + version + " =====\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        child = pb.start();
        childVersion = version;
        log("server " + version + " started (pid " + child.pid() + ", port " + port + ")");
    }

    void stopChild() {
        Process p = child;
        if (p == null || !p.isAlive()) return;
        p.destroy();
        try { if (!p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly().waitFor(); } catch (InterruptedException ignore) { p.destroyForcibly(); }
    }

    /** True when the server answers /api/system/version as <version> within the time allowed; false when it stops or never does. */
    boolean waitHealthy(String version, int seconds) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI uri = URI.create("http://127.0.0.1:" + get("port", "8080") + "/api/system/version");
        long until = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < until) {
            if (!child.isAlive()) { lastWhy = "the new version stopped by itself (exit code " + child.exitValue() + ")"; return false; }
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200 && version.equals(field(r.body(), "version"))) return true;
            } catch (Exception ignore) { /* not up yet */ }
            try { Thread.sleep(1500); } catch (InterruptedException e) { return false; }
        }
        lastWhy = "the new version did not answer within " + seconds + " seconds";
        return false;
    }

    String lastWhy = "";

    // ------------------------------------------------------------------ database backup and restore
    Map<String, String> pgEnv(ProcessBuilder pb) {
        Map<String, String> e = pb.environment();
        if (pg.containsKey("PGPASSWORD")) e.put("PGPASSWORD", pg.get("PGPASSWORD"));
        return e;
    }

    int run(List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pgEnv(pb);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve("launcher.log").toFile()));
        Process p = pb.start();
        if (!p.waitFor(30, java.util.concurrent.TimeUnit.MINUTES)) { p.destroyForcibly(); return -1; }
        return p.exitValue();
    }

    List<String> pgCmd(String tool, String exe, String... rest) {
        List<String> c = new ArrayList<>(List.of(get(tool, exe), "-h", pg.get("PGHOST"), "-p", pg.get("PGPORT")));
        if (pg.containsKey("PGUSER")) c.addAll(List.of("-U", pg.get("PGUSER")));
        c.addAll(List.of(rest));
        return c;
    }

    boolean backup(Path file) throws Exception {
        int rc = run(pgCmd("pgdump", "pg_dump", "-F", "c", "-f", file.toString(), pg.getOrDefault("PGDATABASE", "design_to_cost")));
        return rc == 0 && Files.isRegularFile(file) && Files.size(file) > 0;
    }

    boolean restore(Path file) throws Exception {
        String db = pg.getOrDefault("PGDATABASE", "design_to_cost");
        // the database goes back EXACTLY as the backup: anything the new version added is removed first
        int rc = run(pgCmd("psql", "psql", "-d", db, "-v", "ON_ERROR_STOP=1", "-c", "DROP SCHEMA public CASCADE;"));
        if (rc != 0) return false;
        // ...and the empty schema is made the way PostgreSQL itself makes it (owner, access for everyone, its comment),
        // so the restored database is identical to the original, not just similar
        rc = run(pgCmd("psql", "psql", "-d", db, "-v", "ON_ERROR_STOP=1", "-c",
                "CREATE SCHEMA public AUTHORIZATION pg_database_owner; GRANT USAGE ON SCHEMA public TO PUBLIC; COMMENT ON SCHEMA public IS 'standard public schema';"));
        if (rc != 0) rc = run(pgCmd("psql", "psql", "-d", db, "-v", "ON_ERROR_STOP=1", "-c",
                "CREATE SCHEMA public; GRANT ALL ON SCHEMA public TO PUBLIC; COMMENT ON SCHEMA public IS 'standard public schema';")); // PostgreSQL 13 and older
        if (rc != 0) return false;
        rc = run(pgCmd("pgrestore", "pg_restore", "--no-owner", "-d", db, file.toString()));
        if (rc != 0) log("pg_restore ended with code " + rc + " (warnings are normal) -- checking the data");
        return run(pgCmd("psql", "psql", "-d", db, "-v", "ON_ERROR_STOP=1", "-c", "SELECT 1 FROM companies LIMIT 1")) == 0;
    }

    // ------------------------------------------------------------------ the update
    void lastUpdate(String status, String from, String to, String detail, String backup, Boolean dbRestored) throws IOException {
        write(appDir.resolve("last-update.json"), "{\"status\":\"" + status + "\",\"from\":\"" + esc(from) + "\",\"to\":\"" + esc(to) + "\",\"at\":\"" + Instant.now()
                + "\",\"detail\":\"" + esc(detail) + "\",\"backup\":\"" + esc(backup) + "\"" + (dbRestored == null ? "" : ",\"dbRestored\":" + dbRestored) + "}");
    }

    /** launcher.properties is read again for every update, so a setting can be changed without restarting the Launcher. */
    void reloadConfig() {
        Path p = appDir.resolve("launcher.properties");
        if (!Files.isRegularFile(p)) return;
        try (var in = Files.newInputStream(p)) { Properties n = new Properties(); n.load(in); cfg.clear(); cfg.putAll(n); loadPg(); } catch (IOException ignore) { /* keep the old settings */ }
    }

    void doUpdate() throws Exception {
        reloadConfig();
        Path applyFile = appDir.resolve("apply.json");
        String json = read(applyFile);
        String target = field(json, "version"), from = current();
        boolean restoreDb = !json.replaceAll("\\s", "").contains("\"restoreDbOnFail\":false");
        Files.deleteIfExists(applyFile);                 // never retried by itself, whatever happens next
        log("update requested: " + from + " -> " + target);
        Path rel = releases.resolve(target);
        if (!target.matches("V\\d+(\\.\\d+){0,2}") || !Files.isRegularFile(rel.resolve("manifest.json")) || !Files.isRegularFile(rel.resolve("design-to-cost.jar"))) {
            lastUpdate("failed", from, target, "Version " + target + " is not completely installed. " + from + " keeps running.", "", null);
            event("update-failed", target, "not installed completely");
            return;
        }
        if (target.equals(from)) return;
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmm"));
        Path bk = backups.resolve("pre-" + target + "_" + ts + ".backup");
        log("saving the database to " + bk.getFileName());
        if (!backup(bk)) {
            Files.deleteIfExists(bk);
            lastUpdate("failed", from, target, "The database backup failed, so the update was not started. " + from + " keeps running. See logs\\launcher.log.", "", null);
            event("update-failed", target, "database backup failed");
            log("BACKUP FAILED -- update cancelled");
            return;
        }
        String oldPrev = read(appDir.resolve("previous.txt"));
        write(appDir.resolve("previous.txt"), from);
        write(appDir.resolve("current.txt"), target);
        lastUpdate("running", from, target, "Starting " + target + " ...", bk.getFileName().toString(), null);
        startChild(target);
        if (waitHealthy(target, num("healthTimeoutSec", 240))) {
            lastUpdate("ok", from, target, target + " is running.", bk.getFileName().toString(), null);
            event("update-ok", target, "from " + from + "; backup " + bk.getFileName());
            log("UPDATE OK: " + target + " is running");
            return;
        }
        String why = lastWhy;
        log("UPDATE FAILED: " + why);
        stopChild();
        child = null;
        boolean restored = true;
        if (restoreDb) {
            log("putting the database back from " + bk.getFileName());
            restored = restore(bk);
        }
        write(appDir.resolve("current.txt"), from);
        if (oldPrev.isEmpty()) Files.deleteIfExists(appDir.resolve("previous.txt")); else write(appDir.resolve("previous.txt"), oldPrev);
        if (restored) {
            lastUpdate("failed", from, target, "Update to " + target + " failed: " + why + ". " + from + " is running again" + (restoreDb ? ", database put back from the backup." : "."), bk.getFileName().toString(), restoreDb);
            event("update-failed", target, why + "; back on " + from);
        } else {
            write(appDir.resolve("manual-restore-needed.txt"), "The update to " + target + " failed and the database could NOT be put back automatically.\r\n"
                    + "Backup file: " + bk + "\r\nPut it back with:  restore-backup.cmd " + bk.getFileName() + "\r\n(that is: java Launcher.java <App folder> restore <backup file>). The server stays stopped until then.\r\n");
            lastUpdate("failed", from, target, "Update to " + target + " failed (" + why + ") and the database restore failed. The server is stopped. Restore " + bk.getFileName() + " by hand.", bk.getFileName().toString(), false);
            event("update-failed", target, why + "; DATABASE RESTORE FAILED");
            log("DATABASE RESTORE FAILED -- see manual-restore-needed.txt");
        }
    }

    // ------------------------------------------------------------------ main loop
    void run() throws Exception {
        log("Launcher started in " + appDir + " (Java " + System.getProperty("java.version") + ")");
        Runtime.getRuntime().addShutdownHook(new Thread(this::stopChild));
        while (true) {
            try {
                Path hold = appDir.resolve("manual-restore-needed.txt");
                if (Files.exists(hold)) { log("waiting: " + hold.getFileName() + " exists (restore the database by hand, then delete it)"); Thread.sleep(60_000); continue; }
                if (Files.exists(appDir.resolve("apply.json")) && (child == null || !child.isAlive())) {
                    doUpdate();
                    if (Files.exists(hold)) continue;   // the database could not be put back: nothing may start on it
                }
                if (child == null || !child.isAlive()) {
                    String v = current();
                    if (v.isEmpty()) { log("No installed version found in " + releases + " -- waiting"); Thread.sleep(30_000); continue; }
                    startChild(v);
                }
                int code = child.waitFor();
                log("server " + childVersion + " stopped (exit code " + code + ")");
                child = null;
                if (code == EXIT_UPDATE || Files.exists(appDir.resolve("apply.json"))) continue;
                Thread.sleep(num("restartDelaySec", 10) * 1000L);
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                log("Launcher error: " + e);
                Thread.sleep(10_000);
            }
        }
    }
}
