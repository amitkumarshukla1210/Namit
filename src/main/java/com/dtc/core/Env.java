package com.dtc.core;

/**
 * Settings lookup -- the same names the Node backend reads from process.env
 * (PGHOST, JWT_SECRET, BOOTSTRAP_ADMIN_LOGIN_ID, ...). In the Spring app this
 * reads Windows environment variables first, then the Node backend's own .env.
 */
@FunctionalInterface
public interface Env {
    String get(String name);

    /** process.env.NAME || fallback */
    default String or(String name, String fallback) {
        String v = get(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    /** Number(process.env.NAME || fallback), falling back on text that is not a number. */
    default double number(String name, double fallback) {
        String v = get(name);
        if (v == null || v.isEmpty()) return fallback;
        double d = Js.stringToNumber(v);
        return Double.isNaN(d) ? fallback : d;
    }
}
