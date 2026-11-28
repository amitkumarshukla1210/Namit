import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Release tool -- makes and checks Design to Cost version packages (.dtcpkg) on Amit's PC.
 *
 *   java ReleaseTool.java keygen <folder>
 *       once: makes release-private.pem (KEEP SECRET, back it up) and release-public.pem (goes into the server)
 *   java ReleaseTool.java pack --version V1 --name "text" [--notes "text"] [--requires V0] [--product X (tests only)]
 *                              --jar <design-to-cost.jar> --html <Design to Cost.html> --db <db folder> --key <private.pem> --out <file.dtcpkg>
 *   java ReleaseTool.java verify <file.dtcpkg> <release-public.pem>
 *   java ReleaseTool.java unpack <file.dtcpkg> <release-public.pem> <App folder>
 *       first install: checks the package and puts it in <App>\releases\Vn (sets current.txt when there is none)
 *
 * A package is a zip: manifest.json + manifest.sig (Ed25519 over manifest.json) + the files the manifest lists, each with its SHA-256.
 */
public class ReleaseTool {
    static final Pattern VERSION = Pattern.compile("^V\\d{1,4}(\\.\\d{1,4}){0,2}$");
    static final List<String> REQUIRED = List.of("design-to-cost.jar", "Design to Cost.html", "db/schema.sql");

    public static void main(String[] a) throws Exception {
        if (a.length == 0) usage();
        switch (a[0]) {
            case "keygen" -> keygen(Path.of(a[1]));
            case "pack" -> pack(opts(a));
            case "verify" -> { Info i = check(Path.of(a[1]), Path.of(a[2]), null); System.out.println("OK  " + i.version + "  (" + i.files.size() + " files, signature valid)"); }
            case "unpack" -> unpack(Path.of(a[1]), Path.of(a[2]), Path.of(a[3]));
            default -> usage();
        }
    }

    static void usage() {
        System.err.println("usage: ReleaseTool keygen <folder> | pack --version V1 --name ... --jar ... --html ... --db ... --key ... --out ... | verify <pkg> <pub> | unpack <pkg> <pub> <App>");
        System.exit(2);
    }

    static Map<String, String> opts(String[] a) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 1; i + 1 < a.length; i += 2) m.put(a[i].replaceFirst("^--", ""), a[i + 1]);
        return m;
    }

    // ------------------------------------------------------------------ keys
    static void keygen(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path priv = dir.resolve("release-private.pem"), pub = dir.resolve("release-public.pem");
        if (Files.exists(priv)) { System.err.println("A release key already exists in " + dir + " -- not replaced (a new key would make every old package and the installed server refuse each other)."); System.exit(1); }
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(priv, pem("PRIVATE KEY", kp.getPrivate().getEncoded()), StandardCharsets.US_ASCII);
        Files.writeString(pub, pem("PUBLIC KEY", kp.getPublic().getEncoded()), StandardCharsets.US_ASCII);
        System.out.println("Made " + priv + "  (SECRET: keep a copy somewhere safe, never send it to anyone)");
        System.out.println("Made " + pub);
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    static byte[] unpem(Path p) throws IOException {
        return Base64.getDecoder().decode(Files.readString(p).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""));
    }

    // ------------------------------------------------------------------ pack
    static String sha(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(p)) { byte[] b = new byte[1 << 16]; for (int r; (r = in.read(b)) > 0; ) md.update(b, 0, r); }
        StringBuilder s = new StringBuilder();
        for (byte x : md.digest()) s.append(String.format("%02x", x));
        return s.toString();
    }

    static String js(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : (s == null ? "" : s).toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') { /* skip */ }
            else if (c < 32 || c > 126) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    static void pack(Map<String, String> o) throws Exception {
        String version = o.get("version");
        if (version == null || !VERSION.matcher(version).matches()) throw new IllegalArgumentException("--version must look like V1, V2, V1.1");
        Map<String, Path> files = new LinkedHashMap<>();
        files.put("design-to-cost.jar", Path.of(o.get("jar")));
        files.put("Design to Cost.html", Path.of(o.get("html")));
        Path db = Path.of(o.get("db"));
        files.put("db/schema.sql", db.resolve("schema.sql"));
        Path mig = db.resolve("migrations");
        if (Files.isDirectory(mig)) try (Stream<Path> s = Files.list(mig)) {
            List<Path> l = new ArrayList<>();
            s.filter(p -> p.getFileName().toString().endsWith(".sql")).forEach(l::add);
            l.sort(null);
            for (Path p : l) files.put("db/migrations/" + p.getFileName(), p);
        }
        for (var e : files.entrySet()) if (!Files.isRegularFile(e.getValue())) throw new IllegalArgumentException("Missing file: " + e.getValue());
        StringBuilder m = new StringBuilder("{\"product\":" + js(o.getOrDefault("product", "DesignToCost")) + ",\"version\":" + js(version) + ",\"name\":" + js(o.getOrDefault("name", version))
                + ",\"notes\":" + js(o.getOrDefault("notes", "")) + ",\"created\":" + js(Instant.now().toString()));
        if (o.containsKey("requires")) m.append(",\"requires\":").append(js(o.get("requires")));
        m.append(",\"files\":[");
        boolean first = true;
        for (var e : files.entrySet()) {
            if (!first) m.append(',');
            first = false;
            m.append("{\"path\":" + js(e.getKey()) + ",\"sha256\":\"" + sha(e.getValue()) + "\",\"size\":" + Files.size(e.getValue()) + "}");
        }
        m.append("]}");
        byte[] mb = m.toString().getBytes(StandardCharsets.UTF_8);
        PrivateKey key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(unpem(Path.of(o.get("key")))));
        Signature sg = Signature.getInstance("Ed25519");
        sg.initSign(key);
        sg.update(mb);
        String sig = Base64.getEncoder().encodeToString(sg.sign());
        Path out = Path.of(o.get("out")).toAbsolutePath();
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(out))) {
            z.putNextEntry(new ZipEntry("manifest.json")); z.write(mb); z.closeEntry();
            z.putNextEntry(new ZipEntry("manifest.sig")); z.write(sig.getBytes(StandardCharsets.US_ASCII)); z.closeEntry();
            for (var e : files.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); Files.copy(e.getValue(), z); z.closeEntry(); }
        }
        System.out.println("Made " + out + "  (" + Files.size(out) / 1024 / 1024 + " MB, " + files.size() + " files, version " + version + ")");
    }

    // ------------------------------------------------------------------ verify / unpack
    record Info(String version, Map<String, String> files, byte[] manifest) {}

    /** Checks the signature and every file; with a target folder the files are also written there. */
    static Info check(Path pkg, Path pubFile, Path target) throws Exception {
        PublicKey pub = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(unpem(pubFile)));
        try (ZipFile z = new ZipFile(pkg.toFile())) {
            ZipEntry me = z.getEntry("manifest.json"), se = z.getEntry("manifest.sig");
            if (me == null || se == null) throw new IOException("Not a version package (manifest or signature missing).");
            byte[] mb = z.getInputStream(me).readAllBytes(), sb = z.getInputStream(se).readAllBytes();
            Signature sg = Signature.getInstance("Ed25519");
            sg.initVerify(pub);
            sg.update(mb);
            if (!sg.verify(Base64.getDecoder().decode(new String(sb, StandardCharsets.US_ASCII).replaceAll("\\s", ""))))
                throw new IOException("The package signature is wrong -- not made with your release key, or changed.");
            String text = new String(mb, StandardCharsets.UTF_8);
            Matcher vm = Pattern.compile("\"version\":\"(V[0-9.]+)\"").matcher(text);
            if (!vm.find() || !VERSION.matcher(vm.group(1)).matches()) throw new IOException("Bad version in the package.");
            Map<String, String> files = new LinkedHashMap<>();
            Matcher fm = Pattern.compile("\\{\"path\":\"([^\"]+)\",\"sha256\":\"([0-9a-f]{64})\"").matcher(text);
            while (fm.find()) files.put(fm.group(1), fm.group(2));
            for (String r : REQUIRED) if (!files.containsKey(r)) throw new IOException("Package incomplete: " + r + " missing.");
            for (var e : files.entrySet()) {
                String p = e.getKey();
                if (p.contains("..") || p.startsWith("/") || p.contains("\\") || p.startsWith("manifest.")) throw new IOException("File name not allowed: " + p);
                ZipEntry ze = z.getEntry(p);
                if (ze == null) throw new IOException("Package incomplete: " + p + " missing.");
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                Path out = target == null ? null : target.resolve(p).normalize();
                if (out != null) { if (!out.startsWith(target)) throw new IOException("File name not allowed: " + p); Files.createDirectories(out.getParent()); }
                try (InputStream in = z.getInputStream(ze); OutputStream os = out == null ? OutputStream.nullOutputStream() : Files.newOutputStream(out)) {
                    byte[] b = new byte[1 << 16];
                    for (int r; (r = in.read(b)) > 0; ) { md.update(b, 0, r); os.write(b, 0, r); }
                }
                StringBuilder h = new StringBuilder();
                for (byte x : md.digest()) h.append(String.format("%02x", x));
                if (!h.toString().equals(e.getValue())) throw new IOException("The file " + p + " is damaged (check number differs).");
            }
            return new Info(vm.group(1), files, mb);
        }
    }

    static void unpack(Path pkg, Path pub, Path app) throws Exception {
        Path tmp = Files.createTempDirectory(app.toAbsolutePath().getParent() == null ? Path.of(".") : app.toAbsolutePath().getParent(), "dtc-unpack-");
        try {
            Info i = check(pkg, pub, tmp);
            Files.write(tmp.resolve("manifest.json"), i.manifest);
            Path rel = app.resolve("releases").resolve(i.version);
            if (Files.exists(rel)) throw new IOException(i.version + " is already installed in " + app);
            Files.createDirectories(rel.getParent());
            Files.move(tmp, rel, StandardCopyOption.ATOMIC_MOVE);
            Path cur = app.resolve("current.txt");
            if (!Files.exists(cur)) Files.writeString(cur, i.version);
            System.out.println("Installed " + i.version + " in " + rel);
        } finally {
            if (Files.exists(tmp)) try (Stream<Path> s = Files.walk(tmp)) { for (Path p : (Iterable<Path>) s.sorted(java.util.Comparator.reverseOrder())::iterator) Files.deleteIfExists(p); }
        }
    }
}
