package com.dtc.core;

/** A deliberate HTTP error answer: {"error": message} with this status (Node: res.status(n).json({error})).
 *  Stage L: an optional code ({"error", "code"}) lets the page tell e.g. "already decided" from "no permission". */
public final class ApiError extends RuntimeException {
    public final int status;
    public final String code;

    public ApiError(int status, String message) {
        this(status, message, null);
    }

    public ApiError(int status, String message, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }
}
