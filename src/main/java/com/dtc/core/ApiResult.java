package com.dtc.core;

/** Status + JSON body of one answer (Node: res.status(n).json(body)). */
public record ApiResult(int status, Object body) {
    public static ApiResult ok(Object body) {
        return new ApiResult(200, body);
    }

    public static ApiResult created(Object body) {
        return new ApiResult(201, body);
    }
}
