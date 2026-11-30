/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.domain.auth.UserContext;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Short keyset tokens are bound to the caller, resource and canonical query, across instances. */
@Component
public final class WorkbenchQueryCursor {
    private final WorkbenchTaskJson json;
    private final WorkbenchProperties config;
    public WorkbenchQueryCursor(WorkbenchTaskJson json, WorkbenchProperties config) {
        this.json = json;
        this.config = config;
    }
    public String binding(UserContext user, String resource, Map<String, ?> criteria) {
        var scope = json.object().put("tenant", user.tenantId()).put("user", user.ownerUserId()).put("resource", resource);
        scope.set("criteria", json.tree(criteria));
        return json.hash(scope);
    }
    public record Position(String id, String value) { }
    public String encode(String binding, Position p) {
        var data = json.object().put("binding", binding).put("id", p.id()).put("value", p.value());
        byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString(bytes) + "." + encoder.encodeToString(sign(bytes));
    }
    public Position decode(String binding, String cursor) {
        if (cursor == null) return null;
        if (cursor.length() > 4096) throw WorkbenchTaskJson.bad("cursor");
        int dot = cursor.indexOf('.');
        if (dot <= 0) throw WorkbenchTaskJson.bad("cursor");
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(cursor.substring(0, dot));
            byte[] signature = Base64.getUrlDecoder().decode(cursor.substring(dot + 1));
            if (!MessageDigest.isEqual(sign(bytes), signature)) throw WorkbenchTaskJson.bad("cursor");
            ObjectNode data = json.read(new String(bytes, StandardCharsets.UTF_8));
            if (!binding.equals(data.path("binding").textValue()) || !data.path("id").isTextual()) {
                throw WorkbenchTaskJson.bad("cursor");
            }
            return new Position(data.get("id").textValue(), data.path("value").textValue());
        } catch (IllegalArgumentException ex) {
            throw WorkbenchTaskJson.bad("cursor");
        }
    }
    private byte[] sign(byte[] data) {
        String key = config.getSigningKey();
        if (key == null || key.length() < 32) throw new WorkbenchTaskFault(503, "CURSOR_SIGNING_KEY_REQUIRED");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update("workbench/read-cursor/v1:".getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
