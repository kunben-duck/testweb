/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.huawei.it.ex.one.application.service.workbench;

import com.huawei.it.ex.one.application.config.WorkbenchProperties;
import com.huawei.it.ex.one.application.integration.agent.DomainAgentRequest;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.CreationScope;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchAuthorizationPort.MachineGrant;
import com.huawei.it.ex.one.application.integration.identity.WorkbenchIdentityTrust;

import com.fasterxml.jackson.databind.node.ObjectNode;

import reactor.core.publisher.Mono;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@Component
public class WorkbenchTaskAccess {
    public static final class Caller {
        private final MachineGrant grant;
        private final String actingAgent;

        Caller(MachineGrant grant) { this(grant, null); }

        private Caller(MachineGrant grant, String actingAgent) {
            if (grant == null || !present(grant.tenant())) throw missingIdentity();
            if (!present(grant.app()) || grant.agents().stream().noneMatch(WorkbenchTaskAccess::present)) {
                throw WorkbenchTaskJson.denied();
            }
            this.grant = grant;
            this.actingAgent = actingAgent;
        }

        public String tenant() { return grant.tenant(); }
        /** Business app for creation, or the verified acting agent for a sync. Not a physical client ID. */
        public String id() { return actingAgent == null ? grant.app() : actingAgent; }
        public boolean canRepresent(String id) {
            return present(id) && (actingAgent == null || actingAgent.equals(id)) && grant.agents().contains(id);
        }
        public void agent(String id) {
            if (!canRepresent(id)) throw WorkbenchTaskJson.denied();
        }
        public void app(String id) {
            if (!grant.app().equals(id)) throw WorkbenchTaskJson.denied();
        }
        public void user(String id) {
            if (!present(id) || !grant.delegatedUsers().contains(id)) throw WorkbenchTaskJson.denied();
        }
        public void handoff(String target) {
            if (!present(target) || !grant.handoffCandidates().contains(target)) throw WorkbenchTaskJson.denied();
        }
        public Caller asAgent(String id) {
            agent(id);
            return new Caller(grant, id);
        }
    }

    private final WorkbenchProperties properties;
    private final WorkbenchTaskJson json;
    private final WorkbenchAgentSkills skills;
    private final WorkbenchAuthorizationPort authorization;
    private final WorkbenchIdentityTrust identity;

    private static final WorkbenchAuthorizationPort DENY = new WorkbenchAuthorizationPort() { };
    private static final long PROOF_SECONDS = 300;

    public WorkbenchTaskAccess(WorkbenchProperties properties, WorkbenchTaskJson json, WorkbenchAgentSkills skills) {
        this(properties, json, skills, Optional.empty(), new WorkbenchIdentityTrust(null));
    }

    @Autowired
    public WorkbenchTaskAccess(WorkbenchProperties properties, WorkbenchTaskJson json, WorkbenchAgentSkills skills,
            Optional<WorkbenchAuthorizationPort> authorization, WorkbenchIdentityTrust identity) {
        this.properties = properties;
        this.json = json;
        this.skills = skills;
        this.authorization = authorization.orElse(DENY);
        this.identity = identity;
    }

    public Caller authenticate() {
        if (!enabled()) throw WorkbenchTaskJson.missing();
        return authorization.machine().map(Caller::new).orElseThrow(WorkbenchTaskAccess::missingIdentity);
    }

    public Mono<Caller> authenticateReactive() {
        if (!enabled()) return Mono.error(WorkbenchTaskJson.missing());
        return Mono.defer(authorization::machineReactive).map(Caller::new)
                .switchIfEmpty(Mono.error(WorkbenchTaskAccess::missingIdentity));
    }

    private static WorkbenchTaskFault missingIdentity() {
        return new WorkbenchTaskFault(401, "SERVICE_IDENTITY_REQUIRED");
    }

    public String issue(DomainAgentRequest request) {
        if (!canSign() || !identity.verified() || request == null || request.user() == null) return null;
        if (!present(request.user().tenantId()) || !present(request.user().ownerUserId())
                || !present(request.sessionId()) || !present(request.runId())) return null;
        String agent = skills.agent(request.user().tenantId(), request.domainAgentId());
        if (agent == null) return null;
        var scope = new CreationScope(request.user(), request.sessionId(), request.runId(), agent, request.domainAgentId());
        String app = authorization.creationApp(scope).orElse(null);
        if (!present(app)) return null;
        ObjectNode claims = json.object().put("tenant", request.user().tenantId()).put("app", app)
                .put("user", request.user().ownerUserId()).put("session", request.sessionId())
                .put("run", request.runId()).put("agent", agent).put("skillId", request.domainAgentId())
                .put("expires", expiry());
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                claims.toString().getBytes(StandardCharsets.UTF_8));
        String token = payload + "." + sign("create:" + payload);
        return token.length() <= 4096 ? token : null;
    }
    public ObjectNode verify(String token, Caller caller, String agent, String user) {
        if (!canSign() || token == null || token.length() > 4096) throw WorkbenchTaskJson.denied();
        String[] pieces = token.split("\\.", -1);
        if (pieces.length != 2 || !equal(sign("create:" + pieces[0]), pieces[1])) throw WorkbenchTaskJson.denied();
        ObjectNode c = json.read(new String(Base64.getUrlDecoder().decode(pieces[0]), StandardCharsets.UTF_8));
        caller.app(c.path("app").textValue());
        caller.user(user);
        caller.agent(agent);
        if (c.path("expires").asLong() <= Instant.now().getEpochSecond() || !present(c.path("run").textValue())
                || !present(c.path("session").textValue())) throw WorkbenchTaskJson.denied();
        if (!caller.tenant().equals(c.path("tenant").textValue()) || !user.equals(c.path("user").textValue())
                || !agent.equals(c.path("agent").textValue())) throw WorkbenchTaskJson.denied();
        String skill = skills.skill(caller.tenant(), agent);
        if (skill == null || !skill.equals(c.path("skillId").textValue())) throw WorkbenchTaskJson.denied();
        return c;
    }
    private boolean canSign() {
        return enabled() && present(properties.getSigningKey()) && properties.getSigningKey().length() >= 32;
    }
    private static boolean present(String id) { return id != null && !id.isBlank(); }
    private static long expiry() { return Instant.now().plusSeconds(PROOF_SECONDS).getEpochSecond(); }
    public boolean enabled() { return properties.isEnabled(); }

    /** Presentation receipt: bound to one Run and not valid as a creation credential. */
    String receipt(String task, String run, String session) {
        return proof(new Presentation("reference", task, run, session, 0));
    }
    /** Authenticates a Run presentation at a task version; not permission to execute a user command. */
    String actionProof(String task, String run, String session, long version) {
        return version > 0 ? proof(new Presentation("action", task, run, session, version)) : null;
    }
    public boolean validAction(String task, String run, String session, long version, String proof) {
        return version > 0 && valid(new Presentation("action", task, run, session, version), proof);
    }
    public boolean validReference(String task, String run, String session, String proof) {
        return task != null && task.matches("task_[0-9a-f]{32}") && valid(new Presentation("reference", task, run, session, 0), proof);
    }

    private record Presentation(String purpose, String task, String run, String session, long version) {
        boolean complete() { return present(task) && present(run) && present(session); }
    }
    private String proof(Presentation binding) {
        if (!canSign() || !binding.complete()) return null;
        long expires = expiry();
        return expires + "." + signature(binding, expires);
    }
    private boolean valid(Presentation binding, String proof) {
        if (!canSign() || !binding.complete() || proof == null || proof.length() > 80) return false;
        String[] parts = proof.split("\\.", -1);
        if (parts.length != 2 || !parts[0].matches("[1-9][0-9]{0,17}")) return false;
        long expires = Long.parseLong(parts[0]);
        return expires > Instant.now().getEpochSecond() && equal(signature(binding, expires), parts[1]);
    }
    private String signature(Presentation b, long expires) {
        return sign(json.array().add(b.purpose()).add(b.task()).add(b.run()).add(b.session()).add(b.version()).add(expires).toString());
    }
    private String sign(String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(properties.getSigningKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot sign task creation context", ex);
        }
    }
    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
