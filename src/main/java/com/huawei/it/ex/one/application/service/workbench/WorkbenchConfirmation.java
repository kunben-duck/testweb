/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** In-process integration for a trusted confirmation UI. Never exposed as a token-minting HTTP endpoint. */
@Component
public final class WorkbenchConfirmation {
    public record Intent(String tenant, String owner, String sessionId, String taskId, String action,
                         String requestId, String taskVersion, String assignmentVersion) { }
    private final WorkbenchProperties config;
    private final WorkbenchTaskJson json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public WorkbenchConfirmation(WorkbenchProperties config, WorkbenchTaskJson json) {
        this(config, json, Clock.systemUTC());
    }

    WorkbenchConfirmation(WorkbenchProperties config, WorkbenchTaskJson json, Clock clock) {
        this.config = config;
        this.json = json;
        this.clock = clock;
    }

    /** Called only after a trusted integration obtained explicit user intent for these exact coordinates. */
    public String issueAfterConfirmation(Intent intent) {
        long expiry = clock.instant().getEpochSecond() + 300;
        return expiry + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac(intent, expiry));
    }

    Instant verify(Intent intent, String token, boolean historicalReceipt) {
        if (token == null || !token.matches("[0-9]{1,12}\\.[A-Za-z0-9_-]{43}")) throw invalid();
        int dot = token.indexOf('.');
        long expiry = Long.parseLong(token.substring(0, dot));
        long now = clock.instant().getEpochSecond();
        if ((!historicalReceipt && expiry <= now) || expiry > now + 300
                || !MessageDigest.isEqual(mac(intent, expiry), Base64.getUrlDecoder().decode(token.substring(dot + 1)))) {
            throw invalid();
        }
        return Instant.ofEpochSecond(expiry);
    }

    boolean expired(Instant expiry) { return !expiry.isAfter(clock.instant()); }

    private byte[] mac(Intent intent, long expiry) {
        String secret = config.getSigningKey();
        if (secret == null || secret.length() < 32) throw new WorkbenchTaskFault(503, "CONFIRMATION_SIGNING_UNAVAILABLE");
        String input = json.tree(List.of("workbench/confirmed-control/v1", intent.tenant(), intent.owner(),
                intent.sessionId(), intent.taskId(), intent.action(), intent.requestId(), intent.taskVersion(),
                intent.assignmentVersion(), Long.toString(expiry))).toString();
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) { throw new IllegalStateException("Confirmation signing unavailable", ex); }
    }

    private WorkbenchTaskFault invalid() { return new WorkbenchTaskFault(403, "INVALID_CONTROL_CONFIRMATION"); }
}
