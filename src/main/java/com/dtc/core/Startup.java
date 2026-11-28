package com.dtc.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Start-up work, in the same order as server.js start():
 * 1. wait for PostgreSQL (it can start after us at Windows boot),
 * 2. db/migrate.js -- schema.sql on an empty database, then any new db/migrations/*.sql,
 * 3. ensureBootstrapped() -- the company row and first admin, on an empty database only.
 *
 * The SQL files are read from the Node backend's own db folder, so both
 * servers always share ONE set of migrations; the copies bundled in this
 * project are only a fallback when that folder is not found.
 */
public final class Startup {
    private Startup() {}

    public static void run(Db db, Env env, AuthService auth, Path nodeDbDir) throws Exception {
        waitForDatabase(db, env);
        migrate(db, nodeDbDir);
        auth.ensureBootstrapped();
    }

    static void waitForDatabase(Db db, Env env) throws InterruptedException {
        double waitSec = env.number("DB_WAIT_SECONDS", 300);
        long everyMs = (long) env.number("DB_RETRY_MS", 5000);
        long until = System.currentTimeMillis() + (long) (waitSec * 1000);
        for (int attempt = 1; ; attempt++) {
            try {
                db.query("SELECT 1");
                if (attempt > 1) System.out.println("Database is ready (after " + attempt + " tries).");
                return;
            } catch (RuntimeException e) {
                if (System.currentTimeMillis() + everyMs > until) {
                    throw new IllegalStateException("Database not reachable after " + (long) waitSec + "s: " + e.getMessage(), e);
                }
                System.out.println("Waiting for database (try " + attempt + "): " + e.getMessage());
                Thread.sleep(everyMs);
            }
        }
    }

    private static String read(Path nodeDbDir, String relative) throws IOException {
        if (nodeDbDir != null) {
            Path p = nodeDbDir.resolve(relative);
            if (Files.isRegularFile(p)) return Files.readString(p, StandardCharsets.UTF_8);
        }
        try (InputStream in = Startup.class.getResourceAsStream("/db/" + relative)) {
            if (in == null) throw new IOException("SQL file not found: " + relative);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> migrationNames(Path nodeDbDir) throws IOException {
        List<String> names = new ArrayList<>();
        Path dir = nodeDbDir == null ? null : nodeDbDir.resolve("migrations");
        if (dir != null && Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".sql")).forEach(names::add);
            }
        } else {
            try (InputStream in = Startup.class.getResourceAsStream("/db/migrations/index.txt")) {
                if (in != null) {
                    for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                        if (line.trim().endsWith(".sql")) names.add(line.trim());
                    }
                }
            }
        }
        names.sort(null); // 001_..., 002_..., in name order
        return names;
    }

    static void migrate(Db db, Path nodeDbDir) throws Exception {
        boolean exists = Boolean.TRUE.equals(db.query(
                "SELECT EXISTS (\n"
                        + "        SELECT 1 FROM information_schema.tables\n"
                        + "        WHERE table_schema = 'public' AND table_name = 'companies'\n"
                        + "      ) AS exists").first().get("exists"));
        if (exists) {
            System.out.println("Schema already present (companies table exists).");
        } else {
            String sql = read(nodeDbDir, "schema.sql");
            System.out.println("Applying schema.sql ...");
            db.tx(s -> {
                s.script(sql);
                return null;
            });
            System.out.println("Schema applied successfully.");
        }
        db.query("CREATE TABLE IF NOT EXISTS schema_migrations (\n"
                + "    name TEXT PRIMARY KEY,\n"
                + "    applied_at TIMESTAMPTZ NOT NULL DEFAULT now()\n"
                + "  )");
        Set<String> done = new HashSet<>();
        for (Db.Row r : db.query("SELECT name FROM schema_migrations").rows()) done.add(r.str("name"));
        for (String f : migrationNames(nodeDbDir)) {
            if (done.contains(f)) continue;
            String sql = read(nodeDbDir, "migrations/" + f);
            try {
                db.tx(s -> {
                    s.script(sql);
                    s.query("INSERT INTO schema_migrations (name) VALUES ($1)", f);
                    return null;
                });
            } catch (RuntimeException e) {
                throw new IllegalStateException("Migration " + f + " failed: " + e.getMessage(), e);
            }
            System.out.println("Migration applied: " + f);
        }
    }
}
