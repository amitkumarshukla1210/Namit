package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** req.user: the decoded login token { userId, companyId, loginId, displayName, isAdmin, userType, iat, exp }. */
public record AuthUser(ObjectNode claims) {
    public JsonNode companyId() {
        return Js.get(claims, "companyId");
    }

    public JsonNode userId() {
        return Js.get(claims, "userId");
    }

    public JsonNode loginId() {
        return Js.get(claims, "loginId");
    }

    public boolean isAdmin() {
        return Js.truthy(Js.get(claims, "isAdmin"));
    }

    /** req.user.displayName || req.user.loginId -- the name stamped on approvals and uploads. */
    public Object who() {
        return Js.or(Js.get(claims, "displayName"), Js.get(claims, "loginId"));
    }
}
