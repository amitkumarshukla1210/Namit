package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.dtc.core.Js.get;
import static com.dtc.core.Js.truthy;

/** routes/auth.js: login, app-login, change-password, admin user management, first-run bootstrap. */
public final class AuthService {
    private static final String APP_USERS_KEY = "dtc_dashboard_users";
    private static final long FAIL_WINDOW_MS = 15 * 60 * 1000L;

    private final Db db;
    private final Env env;
    private final Jwt jwt;
    private final PasswordHasher bcrypt;
    private final Map<String, List<Long>> failures = new HashMap<>();

    public AuthService(Db db, Env env, Jwt jwt, PasswordHasher bcrypt) {
        this.db = db;
        this.env = env;
        this.jwt = jwt;
        this.bcrypt = bcrypt;
    }

    // ---- token check (middleware/auth.js) -------------------------------------

    /** requireAuth: the user behind "Authorization: Bearer <token>", or a 401. */
    public AuthUser requireAuth(String authorization) {
        String[] parts = (authorization == null ? "" : authorization).split(" ", -1);
        String scheme = parts[0];
        String token = parts.length > 1 ? parts[1] : "";
        if (!"Bearer".equals(scheme) || token.isEmpty()) {
            throw new ApiError(401, "Missing or malformed Authorization header. Expected: Bearer <token>.");
        }
        ObjectNode claims = jwt.verify(token);
        if (claims == null) throw new ApiError(401, "Invalid or expired login token. Please sign in again.");
        return new AuthUser(claims);
    }

    /** requireAdmin */
    public static void requireAdmin(AuthUser u) {
        if (u == null || !u.isAdmin()) throw new ApiError(403, "This action requires an administrator account.");
    }

    private String issueToken(Object userId, Object companyId, Object loginId, Object displayName, Object isAdmin, Object userType) {
        ObjectNode p = Json.object();
        p.set("userId", node(userId));
        p.set("companyId", node(companyId));
        p.set("loginId", node(loginId));
        p.set("displayName", node(displayName));
        p.set("isAdmin", node(isAdmin));
        p.set("userType", node(userType));
        return jwt.sign(p);
    }

    /** bcryptjs only accepts text: any other password value is a server error there too. */
    private static String text(JsonNode v) {
        if (v == null || !v.isTextual()) throw new IllegalArgumentException("Illegal arguments: password must be a string");
        return v.textValue();
    }

    static JsonNode node(Object v) {
        if (v instanceof JsonNode n) return n.isMissingNode() ? Json.MAPPER.nullNode() : n;
        return Json.MAPPER.valueToTree(v);
    }

    // ---- first run ----------------------------------------------------------------

    /** ensureBootstrapped(): the one company row and the first admin, only on an empty database. */
    public void ensureBootstrapped() {
        if (db.query("SELECT company_id FROM companies LIMIT 1").first() != null) return;
        String companyName = env.or("BOOTSTRAP_COMPANY_NAME", "My Company");
        String adminLoginId = env.or("BOOTSTRAP_ADMIN_LOGIN_ID", "Admin");
        String adminPassword = env.or("BOOTSTRAP_ADMIN_PASSWORD", "admin");
        db.tx(s -> {
            Object companyId = s.query("INSERT INTO companies (name) VALUES ($1) RETURNING company_id", companyName)
                    .first().get("company_id");
            String passwordHash = bcrypt.hash(adminPassword);
            s.query("INSERT INTO users (company_id, login_id, display_name, password_hash, is_admin, user_type)\n"
                    + "       VALUES ($1, $2, $3, $4, true, 'admin')", companyId, adminLoginId, adminLoginId, passwordHash);
            return null;
        });
        System.out.println("First-run bootstrap: created company \"" + companyName + "\" and admin login \"" + adminLoginId + "\".");
        System.out.println("IMPORTANT: sign in and change the admin password immediately.");
    }

    // ---- POST /api/auth/login -------------------------------------------------

    public ApiResult login(JsonNode b) {
        JsonNode loginId = get(b, "loginId"), password = get(b, "password");
        if (!truthy(loginId) || !truthy(password)) throw new ApiError(400, "loginId and password are required.");
        Db.Row user = db.query("SELECT * FROM users WHERE login_id = $1", loginId).first();
        if (user == null) throw new ApiError(401, "Invalid login ID or password.");
        if (!bcrypt.matches(text(password), user.str("password_hash"))) {
            throw new ApiError(401, "Invalid login ID or password.");
        }
        String token = issueToken(user.get("user_id"), user.get("company_id"), user.get("login_id"),
                user.get("display_name"), user.get("is_admin"), user.get("user_type"));
        ObjectNode u = Json.object();
        u.set("userId", node(user.get("user_id")));
        u.set("loginId", node(user.get("login_id")));
        u.set("displayName", node(user.get("display_name")));
        u.set("isAdmin", node(user.get("is_admin")));
        u.set("userType", node(user.get("user_type")));
        ObjectNode out = Json.object();
        out.put("token", token);
        out.set("user", u);
        return ApiResult.ok(out);
    }

    // ---- POST /api/auth/app-login ------------------------------------------------
    // The person signs in once with their own app User ID + password (Admin >
    // Access Control, stored as the '__doc__' item 'dtc_dashboard_users').

    private synchronized int recentFailures(String key) {
        long now = System.currentTimeMillis();
        List<Long> list = new ArrayList<>(failures.getOrDefault(key, List.of()));
        list.removeIf(t -> now - t >= FAIL_WINDOW_MS);
        failures.put(key, list);
        return list.size();
    }

    private synchronized void noteFailure(String key) {
        recentFailures(key);
        failures.get(key).add(System.currentTimeMillis());
    }

    private static boolean sameText(String a, String b) {
        byte[] x = a.getBytes(StandardCharsets.UTF_8), y = b.getBytes(StandardCharsets.UTF_8);
        return x.length == y.length && MessageDigest.isEqual(x, y);
    }

    /** JS "a === b" for two JSON values. */
    private static boolean strictEquals(JsonNode a, JsonNode b) {
        if (a.isTextual() && b.isTextual()) return a.textValue().equals(b.textValue());
        if (a.isNumber() && b.isNumber()) return a.doubleValue() == b.doubleValue();
        if (a.isBoolean() && b.isBoolean()) return a.booleanValue() == b.booleanValue();
        if (a.isNull() && b.isNull()) return true;
        return false; // objects/arrays are never === to a freshly parsed value
    }

    public ApiResult appLogin(JsonNode b, String callerAddress) {
        JsonNode loginId = get(b, "loginId"), password = get(b, "password");
        if (!truthy(loginId) || !truthy(password)) throw new ApiError(400, "User ID and password are required.");
        int failLimit = (int) env.number("APP_LOGIN_FAIL_LIMIT", 10);
        String idKey = "id:" + Js.string(loginId).toLowerCase(Locale.ROOT);
        String ipKey = "ip:" + (callerAddress == null ? "" : callerAddress);
        if (recentFailures(idKey) >= failLimit || recentFailures(ipKey) >= failLimit) {
            throw new ApiError(429, "Too many wrong attempts. Please wait 15 minutes and try again.");
        }
        Db.Row dbUser = db.query("SELECT * FROM users WHERE is_admin = true ORDER BY created_at, user_id LIMIT 1").first();
        if (dbUser == null) throw new ApiError(503, "Database is not set up yet.");
        Db.Row doc = db.query(
                "SELECT row_data FROM app_records\n"
                        + "       WHERE company_id = $1 AND collection = '__doc__' AND record_key = $2 AND deleted_at IS NULL",
                dbUser.get("company_id"), APP_USERS_KEY).first();
        JsonNode appUsers = null;
        try {
            if (doc != null && doc.get("row_data") instanceof Db.PgJson pj) {
                JsonNode raw = Json.parse(pj.text()).get("raw");
                if (raw != null && raw.isTextual()) appUsers = Json.parse(raw.textValue());
            }
        } catch (Exception e) {
            appUsers = null;
        }
        ObjectNode match = null;
        if (appUsers != null && appUsers.isArray()) {
            for (JsonNode u : appUsers) {
                if (!(u instanceof ObjectNode o)) continue;
                JsonNode id = o.get("id"), pw = o.get("password");
                if (id != null && strictEquals(id, loginId) && pw != null && pw.isTextual()
                        && sameText(pw.textValue(), Js.string(password))) {
                    match = o;
                    break;
                }
            }
        }
        if (match == null) {
            noteFailure(idKey);
            noteFailure(ipKey);
            throw new ApiError(401, "Invalid User ID or Password.");
        }
        boolean isAdmin = truthy(match.get("isAdmin"));
        JsonNode userType = match.get("userType");
        Object tokenUserType = truthy(userType) ? userType : (isAdmin ? "admin" : "internal");
        String token = issueToken(dbUser.get("user_id"), dbUser.get("company_id"), match.get("id"), match.get("id"),
                isAdmin, tokenUserType);
        ObjectNode appUser = Json.object();
        for (Iterator<Map.Entry<String, JsonNode>> it = match.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (!e.getKey().equals("password")) appUser.set(e.getKey(), e.getValue()); // never send the password back
        }
        ObjectNode user = Json.object();
        user.set("loginId", match.get("id"));
        user.set("displayName", match.get("id"));
        user.put("isAdmin", isAdmin);
        if (appUser.has("userType")) user.set("userType", appUser.get("userType"));
        ObjectNode out = Json.object();
        out.put("token", token);
        out.set("user", user);
        out.set("appUser", appUser);
        return ApiResult.ok(out);
    }

    // ---- POST /api/auth/change-password -------------------------------------------

    public ApiResult changePassword(AuthUser me, JsonNode b) {
        JsonNode currentPassword = get(b, "currentPassword"), newPassword = get(b, "newPassword");
        if (!truthy(currentPassword) || !truthy(newPassword)) {
            throw new ApiError(400, "currentPassword and newPassword are required.");
        }
        if (newPassword.isTextual() && newPassword.textValue().length() < 6
                || newPassword.isArray() && newPassword.size() < 6) throw new ApiError(400, "newPassword must be at least 6 characters.");
        Db.Row user = db.query("SELECT * FROM users WHERE user_id = $1", me.userId()).first();
        if (user == null) throw new IllegalStateException("Signed-in user no longer exists");
        if (!bcrypt.matches(text(currentPassword), user.str("password_hash"))) {
            throw new ApiError(401, "Current password is incorrect.");
        }
        String newHash = bcrypt.hash(text(newPassword));
        db.query("UPDATE users SET password_hash = $1 WHERE user_id = $2", newHash, user.get("user_id"));
        ObjectNode out = Json.object();
        out.put("ok", true);
        return ApiResult.ok(out);
    }

    // ---- admin-only user management ----------------------------------------------

    public ApiResult listUsers(AuthUser me) {
        requireAdmin(me);
        return ApiResult.ok(db.query(
                "SELECT user_id, login_id, display_name, user_level, is_admin, user_type, supplier_id, created_at\n"
                        + "       FROM users WHERE company_id = $1 ORDER BY created_at", me.companyId()).rows());
    }

    public ApiResult createUser(AuthUser me, JsonNode b) {
        requireAdmin(me);
        JsonNode loginId = get(b, "loginId"), password = get(b, "password"), userType = get(b, "userType");
        if (!truthy(loginId) || !truthy(password) || !truthy(userType)) {
            throw new ApiError(400, "loginId, password, and userType are required.");
        }
        String passwordHash = bcrypt.hash(text(password));
        Db.Row row = db.query(
                "INSERT INTO users (company_id, login_id, display_name, password_hash, user_level, is_admin, user_type, supplier_id)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8)\n"
                        + "       RETURNING user_id, login_id, display_name, user_level, is_admin, user_type, supplier_id, created_at",
                me.companyId(), loginId, Js.or(get(b, "displayName"), loginId), passwordHash,
                Js.or(get(b, "userLevel"), null), truthy(get(b, "isAdmin")), userType,
                Js.or(get(b, "supplierId"), null)).first();
        return ApiResult.created(row);
    }

    public ApiResult updateUser(AuthUser me, String id, JsonNode b) {
        requireAdmin(me);
        Db.Row row = db.query(
                "UPDATE users SET\n"
                        + "         display_name = COALESCE($1, display_name),\n"
                        + "         user_level = COALESCE($2, user_level),\n"
                        + "         is_admin = COALESCE($3, is_admin),\n"
                        + "         user_type = COALESCE($4, user_type),\n"
                        + "         supplier_id = COALESCE($5, supplier_id)\n"
                        + "       WHERE user_id = $6 AND company_id = $7\n"
                        + "       RETURNING user_id, login_id, display_name, user_level, is_admin, user_type, supplier_id",
                get(b, "displayName"), get(b, "userLevel"), get(b, "isAdmin"), get(b, "userType"), get(b, "supplierId"),
                id, me.companyId()).first();
        if (row == null) throw new ApiError(404, "User not found.");
        return ApiResult.ok(row);
    }
}
