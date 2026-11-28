package com.dtc.core;

/** bcrypt, compatible with the Node backend's bcryptjs hashes ($2a$/$2b$, cost 10). */
public interface PasswordHasher {
    String hash(String password);

    boolean matches(String password, String hash);
}
