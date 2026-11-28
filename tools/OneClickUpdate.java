import java.io.File;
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
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One click (Amit, 2026-11-01): "5 - Update Software (one click).bat" runs this.
 *
 *   1. NEXT-RELEASE.txt (written by Claude with every change: name= / notes=) says what is new;
 *      no file = nothing new to install, nothing is done.
 *   2. The server must be up: GET /api/system/version tells the version running (V7 ...).
 *   3. Next version = the highest of the running one and every Releases\Vn.dtcpkg, + 1.
 *   4. Admin User ID + password are asked (the password is not shown and not kept) and the
 *      normal sign-in is used (POST /api/auth/app-login) -- BEFORE anything slow, so a wrong
 *      password stops at once. Only an Administrator can install; the sign-in itself is unchanged.
 *   5. Database backup ("4 - Backup Database.bat").
 *   6. make-release.cmd Vn "name" "notes"  -> Releases\Vn.dtcpkg (built, signed, verified).
 *   7. Upload + Install, exactly as Admin > Software Update does (POST /api/system/update/upload,
 *      /api/system/update/apply). The Launcher then takes its own full backup, restarts as Vn, and
 *      puts the old version AND the database back by itself if Vn does not answer.
 *   8. Waits until the server answers as Vn (or reports what the Launcher wrote in last-update.json).
 *   9. NEXT-RELEASE.txt is moved to Releases\Vn-release-notes.txt.
 * Every step is written to Releases\one-click-update.log (never the password). Any failure stops
 * at that step with the reason; exit code 0 = Vn is running.
 *
 * Options (the BAT passes --root only; the rest are for testing):
 *   --root <D:\Project\Software>   --base <http://localhost:8080>
 *   --backup-cmd "<command>"  --release-cmd "<command with {V} {NAME} {NOTES}>"  --wait-sec <n>
 */
public class OneClickUpdate {
    static final boolean WIN = System.getProperty("os.name", "").toLowerCase().contains("win");
    static Path log;

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (Stop s) {
            say("");
            say("STOPPED: " + s.getMessage());
            code = 1;
        } catch (Exception e) {
            say("");
            say("STOPPED: " + e);
            code = 1;
        }
        System.exit(code);
    }

    static final class Stop extends RuntimeException {
        Stop(String m) { super(m); }
    }

    /** an option's value; given twice, the later one wins */
    static String opt(String[] a, String k, String def) {
        String v = def;
        for (int i = 0; i + 1 < a.length; i++) if (a[i].equals(k)) v = a[i + 1];
        return v;
    }

    static void say(String s) {
        System.out.println(s);
        if (log != null) {
            try {
                Files.writeString(log, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "  " + s + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignore) { /* the log is a help, never a reason to stop */ }
        }
    }

    static int run(String[] a) throws Exception {
        Path root = Path.of(opt(a, "--root", WIN ? "D:\\Project\\Software" : ".")).toAbsolutePath().normalize();
        Path src = root.resolve("SpringBoot").resolve("design-to-cost");
        Path releases = root.resolve("Releases");
        Path app = root.resolve("App");
        Files.createDirectories(releases);
        log = releases.resolve("one-click-update.log");
        say("================ Design to Cost -- one-click update ================");

        // ---- 1. what is new
        Path next = src.resolve("NEXT-RELEASE.txt");
        if (!Files.isRegularFile(next)) {
            say("Nothing new to install: " + next + " is not there.");
            say("(Claude saves that file with every change. After an update it is moved to Releases.)");
            return 2;
        }
        String[] nn = readNext(next);
        String name = nn[0], notes = nn[1];
        if (name.isEmpty()) throw new Stop(next + " has no name= line.");

        // ---- 2. the server
        Properties lp = new Properties();
        Path lpf = app.resolve("launcher.properties");
        if (Files.isRegularFile(lpf)) try (var r = Files.newBufferedReader(lpf)) { lp.load(r); }
        String base = opt(a, "--base", "http://localhost:" + lp.getProperty("port", "8080").trim());
        int healthSec = 240;
        try { healthSec = Integer.parseInt(lp.getProperty("healthTimeoutSec", "240").trim()); } catch (NumberFormatException ignore) { /* default */ }
        int waitSec = Integer.parseInt(opt(a, "--wait-sec", String.valueOf(healthSec + 360)));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        String[] ver = version(http, base);
        if (ver == null) throw new Stop("The server does not answer at " + base + ". Start it (Windows task \"Design to Cost App\") and click again.");
        if ("true".equals(ver[1])) throw new Stop("The server is in the middle of an update. Wait until it is back, then click again.");
        String running = ver[0];

        // ---- 3. next version
        int top = num(running);
        try (var s = Files.list(releases)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Matcher m = Pattern.compile("^V(\\d{1,4})\\.dtcpkg$").matcher(p.getFileName().toString());
                if (m.matches()) top = Math.max(top, Integer.parseInt(m.group(1)));
            }
        }
        String v = "V" + (top + 1);
        say("Running now : " + running);
        say("New version : " + v + "  -  " + name);
        for (String l : notes.split("\n")) if (!l.isBlank()) say("              " + l.trim());
        say("");

        // ---- 4. sign in (before anything slow)
        String token = signIn(http, base);

        // ---- 5. database backup
        say("[1/5] Database backup ...");
        String backupCmd = opt(a, "--backup-cmd", null);
        int rc = backupCmd != null ? exec(shell(backupCmd), root)
                : exec(helper(releases, "call \"" + root.resolve("4 - Backup Database.bat") + "\""), root);
        if (rc != 0) throw new Stop("The database backup failed (see the lines above). Nothing was changed.");

        // ---- 6. build the version
        say("[2/5] Building " + v + " (this takes a few minutes) ...");
        String flatNotes = cmdSafe(notes.replace("\n", " / "));
        String releaseCmd = opt(a, "--release-cmd", null);
        if (releaseCmd != null) rc = exec(shell(releaseCmd.replace("{V}", v).replace("{NAME}", cmdSafe(name)).replace("{NOTES}", flatNotes)), src);
        else rc = exec(helper(releases, "call \"" + src.resolve("make-release.cmd") + "\" " + v + " \"" + cmdSafe(name) + "\" \"" + flatNotes + "\""), src);
        Path pkg = releases.resolve(v + ".dtcpkg");
        if (rc != 0 || !Files.isRegularFile(pkg)) throw new Stop("Building " + v + " failed (see the lines above). The server was not touched.");

        // ---- 7. upload + install
        say("[3/5] Uploading " + v + ".dtcpkg to the server ...");
        HttpResponse<String> up = http.send(HttpRequest.newBuilder(URI.create(base + "/api/system/update/upload?name=" + v + ".dtcpkg"))
                .timeout(Duration.ofMinutes(10)).header("Authorization", "Bearer " + token).header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofFile(pkg)).build(), HttpResponse.BodyHandlers.ofString());
        if (up.statusCode() != 200) throw new Stop("The server refused the package: " + field(up.body(), "error"));
        if (!v.equals(field(up.body(), "version"))) throw new Stop("The server read the package as " + field(up.body(), "version") + ", not " + v + ".");
        say("[4/5] Installing " + v + " (the server takes its own backup, then restarts) ...");
        long applyAt = System.currentTimeMillis();
        HttpResponse<String> ap = http.send(HttpRequest.newBuilder(URI.create(base + "/api/system/update/apply"))
                .timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"version\":\"" + v + "\"}")).build(), HttpResponse.BodyHandlers.ofString());
        if (ap.statusCode() != 200) throw new Stop("The server did not start the install: " + field(ap.body(), "error"));

        // ---- 8. wait for it
        say("[5/5] Waiting for " + v + " to answer (up to " + (waitSec / 60) + " minutes) ...");
        Path lu = app.resolve("last-update.json");
        long end = System.currentTimeMillis() + waitSec * 1000L;
        int dots = 0;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(5000);
            String[] now = version(http, base);
            if (now != null && v.equals(now[0]) && !"true".equals(now[1])) {
                System.out.println();
                Path keep = releases.resolve(v + "-release-notes.txt");
                Files.move(next, keep, StandardCopyOption.REPLACE_EXISTING);
                say("DONE. " + v + " is running.  (" + name + ")");
                say("Notes kept in " + keep + ". Press Ctrl+F5 in the browser to load the new page.");
                return 0;
            }
            if (Files.isRegularFile(lu) && Files.getLastModifiedTime(lu).toMillis() >= applyAt - 2000) {
                String j = Files.readString(lu);
                if (v.equals(field(j, "to")) && !"ok".equals(field(j, "status")) && now != null && !v.equals(now[0]) && !"true".equals(now[1])) {
                    System.out.println();
                    throw new Stop(v + " was not installed. The Launcher says: " + field(j, "detail") + "  (" + now[0] + " is running; NEXT-RELEASE.txt is kept.)");
                }
            }
            System.out.print(++dots % 12 == 0 ? ".\n" : ".");
            System.out.flush();
        }
        System.out.println();
        throw new Stop(v + " did not answer within " + (waitSec / 60) + " minutes. Look at D:\\Project\\Software\\App\\update.log, or send a screenshot.");
    }

    /** name=... and notes=... (notes may run on over the following lines) */
    static String[] readNext(Path p) throws IOException {
        String name = "";
        StringBuilder notes = new StringBuilder();
        boolean inNotes = false;
        for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            String t = l.replace("\uFEFF", "");
            if (t.trim().startsWith("#")) continue;
            if (t.startsWith("name=")) { name = t.substring(5).trim(); inNotes = false; }
            else if (t.startsWith("notes=")) { notes.append(t.substring(6).trim()); inNotes = true; }
            else if (inNotes && !t.isBlank()) notes.append("\n").append(t.trim());
        }
        return new String[]{name, notes.toString().trim()};
    }

    /**
     * make-release.cmd gets name and notes inside "...": characters cmd treats as commands are left out,
     * and only plain letters go through a Windows command line (Rs for the rupee sign, x for the times sign).
     */
    static String cmdSafe(String s) {
        String t = s.replace("\u20b9", "Rs ").replace("\u00d7", "x").replace("\u2192", "->").replace("\u2014", "-").replace("\u2013", "-")
                .replace("\u2018", "'").replace("\u2019", "'").replace("\u201c", "").replace("\u201d", "").replace("\u2082", "2");
        t = t.replaceAll("[^\\x20-\\x7e]", "");
        return t.replaceAll("[\"%^&|<>!]", " ").replaceAll(" {2,}", " ").trim();
    }

    /** a one-line .cmd in Releases that runs the step (its own window line, no quoting through Java) */
    static List<String> helper(Path releases, String line) throws IOException {
        Path f = releases.resolve("_one-click-step.cmd");
        Files.writeString(f, "@echo off\r\n" + line + "\r\nexit /b %errorlevel%\r\n", StandardCharsets.US_ASCII);
        return List.of("cmd", "/c", f.toString());
    }

    static List<String> shell(String cmd) {
        return WIN ? List.of("cmd", "/c", cmd) : List.of("bash", "-c", cmd);
    }

    /** runs a command in this window (its lines show here); nothing is typed into it (a "pause" just goes on) */
    static int exec(List<String> cmd, Path dir) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT);
        pb.redirectInput(ProcessBuilder.Redirect.from(new File(WIN ? "NUL" : "/dev/null")));
        int rc = pb.start().waitFor();
        say("      (finished, code " + rc + ")");
        return rc;
    }

    static int num(String v) {
        Matcher m = Pattern.compile("^V(\\d{1,4})").matcher(v == null ? "" : v);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** {version, updating} or null when the server does not answer */
    static String[] version(HttpClient http, String base) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/system/version")).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return null;
            return new String[]{field(r.body(), "version"), field(r.body(), "updating")};
        } catch (Exception e) {
            return null;
        }
    }

    static String signIn(HttpClient http, String base) throws Exception {
        java.io.Console con = System.console();
        String id;
        char[] pw;
        say("Sign in as an Administrator to install (the password is not shown and not saved).");
        if (con != null) {
            id = con.readLine("  User ID : ");
            pw = con.readPassword("  Password: ");
        } else {                       // no console window (a test): the two lines come in on the input
            var in = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8));
            System.out.print("  User ID : "); id = in.readLine();
            System.out.print("  Password: "); String p = in.readLine(); pw = p == null ? new char[0] : p.toCharArray();
            System.out.println();
        }
        if (id == null || id.isBlank() || pw == null || pw.length == 0) throw new Stop("User ID and password are needed to install. Nothing was changed.");
        String body = "{\"loginId\":" + jsonStr(id.trim()) + ",\"password\":" + jsonStr(new String(pw)) + "}";
        java.util.Arrays.fill(pw, ' ');
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/api/auth/app-login")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new Stop("Sign-in refused: " + field(r.body(), "error") + " Nothing was changed.");
        String token = field(r.body(), "token");
        if (token.isEmpty()) throw new Stop("Sign-in gave no token. Nothing was changed.");
        if (!Pattern.compile("\"isAdmin\"\\s*:\\s*true").matcher(r.body()).find())
            throw new Stop("User " + id.trim() + " is not an Administrator; only an Administrator can install a version. Nothing was changed.");
        say("  Signed in as " + id.trim() + " (Administrator).");
        return token;
    }

    static String jsonStr(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** a top-level-ish field of a small JSON reply: "k":"text" or "k":true/false/number */
    static String field(String json, String k) {
        if (json == null) return "";
        Matcher m = Pattern.compile("\"" + Pattern.quote(k) + "\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|true|false|-?[0-9.]+)").matcher(json);
        if (!m.find()) return "";
        if (m.group(2) != null) return m.group(2).replace("\\\"", "\"").replace("\\n", " ").replace("\\\\", "\\");
        return m.group(1);
    }
}
