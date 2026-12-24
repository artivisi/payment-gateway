package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.config.AdminSecurityProperties;
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.Permission;
import com.artivisi.paymentgateway.entity.Role;
import com.artivisi.paymentgateway.repository.AuditEventRepository;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import com.artivisi.paymentgateway.service.DeviceAuthService;
import com.artivisi.paymentgateway.service.OperatorService;
import com.artivisi.paymentgateway.service.TotpService;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import dev.samstevens.totp.time.SystemTimeProvider;
import io.restassured.filter.session.SessionFilter;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

/**
 * What a session is worth at each step of the login, and how long it stays worth that.
 *
 * <p>A password alone must open nothing: not a second enrolment, not a device token. A wrong
 * second-factor code must cost something. And an administrator's decision about an account —
 * disabling it, changing its role — must reach the session that is already open.
 */
class AdminAuthHardeningIntegrationTest extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String PASS = "auth-hardening-pass-1";
    private static final Pattern CSRF_FIELD = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");
    private static final Pattern ENROL_SECRET = Pattern.compile("<code[^>]*>([A-Z2-7]{16,})</code>");

    @Autowired OperatorRepository operatorRepository;
    @Autowired RoleRepository roleRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TotpService totpService;
    @Autowired OperatorService operatorService;
    @Autowired DeviceAuthService deviceAuthService;
    @Autowired AuditEventRepository auditEventRepository;
    @Autowired AdminSecurityProperties properties;
    @Autowired ApplicationEventPublisher publisher;

    private Operator seed(String roleName) {
        Operator o = new Operator();
        o.setUsername("auth-hardening-" + SEQ.incrementAndGet());
        o.setPasswordHash(passwordEncoder.encode(PASS));
        o.setFullName(o.getUsername());
        o.setRole(roleRepository.findByName(roleName).orElseThrow());
        o.setEnabled(true);
        o.setMfaEnabled(true);
        o.setMfaSecret(totpService.generateSecret());
        o.setMustChangePassword(false);
        o.setFailedAttempts(0);
        return operatorRepository.save(o);
    }

    private Operator reload(Operator operator) {
        return operatorRepository.findById(operator.getId()).orElseThrow();
    }

    private static String totp(String secret) {
        try {
            return new DefaultCodeGenerator().generate(secret, Math.floorDiv(new SystemTimeProvider().getTime(), 30));
        } catch (CodeGenerationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A six-digit code that is not valid for {@code secret} in any window the verifier accepts. */
    private static String wrongCode(String secret) {
        try {
            long step = Math.floorDiv(new SystemTimeProvider().getTime(), 30);
            DefaultCodeGenerator generator = new DefaultCodeGenerator();
            Set<String> valid = Set.of(generator.generate(secret, step - 1), generator.generate(secret, step),
                    generator.generate(secret, step + 1), generator.generate(secret, step + 2));
            for (int i = 0; ; i++) {
                String candidate = String.format("%06d", i);
                if (!valid.contains(candidate)) {
                    return candidate;
                }
            }
        } catch (CodeGenerationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String csrfFrom(String html) {
        Matcher m = CSRF_FIELD.matcher(html);
        if (!m.find()) {
            throw new IllegalStateException("no _csrf field in page");
        }
        return m.group(1);
    }

    /** The password step only: what an attacker holding a stolen password has. */
    private SessionFilter passwordOnly(Operator operator) {
        SessionFilter session = new SessionFilter();
        String csrf = csrfFrom(given().filter(session).get("/login").asString());
        given().filter(session).redirects().follow(false)
                .formParam("username", operator.getUsername())
                .formParam("password", PASS)
                .formParam("_csrf", csrf)
                .when().post("/login")
                .then().statusCode(302).header("Location", endsWith("/admin"));
        return session;
    }

    private SessionFilter fullLogin(Operator operator) {
        SessionFilter session = passwordOnly(operator);
        String csrf = csrfFrom(given().filter(session).get("/mfa").asString());
        given().filter(session).redirects().follow(false)
                .formParam("code", totp(operator.getMfaSecret()))
                .formParam("_csrf", csrf)
                .when().post("/mfa")
                .then().statusCode(302).header("Location", endsWith("/admin"));
        return session;
    }

    // ------------------------------------------------------------------ finding 1: MFA bypass

    @Test
    void enrolledOperator_cannotEnrolAgainFromAPasswordOnlySession() {
        Operator victim = seed("ADMIN");
        String originalSecret = victim.getMfaSecret();
        SessionFilter session = passwordOnly(victim);
        String csrf = csrfFrom(given().filter(session).get("/mfa").asString());

        // The attacker asks for a fresh enrolment and, if the page is served, answers it correctly
        // for the secret it shows — which is a secret of the attacker's own.
        String page = given().filter(session).redirects().follow(false).get("/mfa/enroll").asString();
        Matcher shown = ENROL_SECRET.matcher(page);
        String attackerSecret = shown.find() ? shown.group(1) : originalSecret;
        given().filter(session).redirects().follow(false)
                .formParam("code", totp(attackerSecret))
                .formParam("_csrf", csrf)
                .when().post("/mfa/enroll");

        assertThat(reload(victim).getMfaSecret()).isEqualTo(originalSecret);
        given().filter(session).redirects().follow(false)
                .when().get("/admin/charges")
                .then().statusCode(302).header("Location", endsWith("/mfa"));
    }

    @Test
    void passwordOnlySession_cannotApproveADeviceCode() {
        Operator victim = seed("ADMIN");
        SessionFilter session = passwordOnly(victim);
        String csrf = csrfFrom(given().filter(session).get("/mfa").asString());

        var start = given().contentType(ContentType.JSON)
                .body(Map.of("clientId", "attacker-cli", "deviceName", "attacker"))
                .when().post("/api/device/code").then().statusCode(200).extract().jsonPath();

        given().filter(session).redirects().follow(false)
                .formParam("code", start.getString("userCode"))
                .formParam("_csrf", csrf)
                .when().post("/device/authorize")
                .then().statusCode(302).header("Location", endsWith("/mfa"));

        given().contentType(ContentType.JSON).body(Map.of("deviceCode", start.getString("deviceCode")))
                .when().post("/api/device/token")
                .then().statusCode(400).body("error", equalTo("authorization_pending"));
    }

    @Test
    void deviceToken_canBeRevokedFromTheAdminUi() {
        Operator admin = seed("ADMIN");
        var start = given().contentType(ContentType.JSON)
                .body(Map.of("clientId", "revoke-test", "deviceName", "revoke-test-device"))
                .when().post("/api/device/code").then().statusCode(200).extract().jsonPath();
        deviceAuthService.authorize(start.getString("userCode"), admin);
        String token = given().contentType(ContentType.JSON)
                .body(Map.of("deviceCode", start.getString("deviceCode")))
                .when().post("/api/device/token").then().statusCode(200).extract().path("accessToken");
        given().header("Authorization", "Bearer " + token)
                .when().get("/api/consumers").then().statusCode(200);
        String tokenId = deviceAuthService.listActive().stream()
                .filter(t -> "revoke-test-device".equals(t.getDeviceName()))
                .findFirst().orElseThrow().getId();

        SessionFilter session = fullLogin(admin);
        String page = given().filter(session).get("/admin/device-tokens").then().statusCode(200)
                .body(containsString("revoke-test-device")).extract().asString();
        given().filter(session).redirects().follow(false)
                .formParam("_csrf", csrfFrom(page))
                .when().post("/admin/device-tokens/" + tokenId + "/revoke")
                .then().statusCode(302).header("Location", endsWith("/admin/device-tokens"));

        given().header("Authorization", "Bearer " + token)
                .when().get("/api/consumers").then().statusCode(401);
    }

    // ------------------------------------------- finding 2: a view permission must not write

    @Test
    void auditor_cannotRunAReconciliation() {
        SessionFilter session = fullLogin(seed("AUDITOR"));
        String csrf = csrfFrom(given().filter(session).get("/change-password").asString());

        given().filter(session).header("X-CSRF-TOKEN", csrf)
                .multiPart("file", "settlement.csv",
                        "vaNumber,bankReference,amount,transactionTime\n".getBytes(), "text/csv")
                .multiPart("escrowCode", "no-such-escrow")
                .multiPart("period", "2026-06-25")
                .multiPart("amountBasis", "GROSS")
                .when().post("/admin/reconciliations/import")
                .then().statusCode(403);

        given().filter(session)
                .formParam("_csrf", csrf)
                .formParam("escrowCode", "no-such-escrow")
                .formParam("period", "2026-06-25")
                .when().post("/admin/reconciliations/pull")
                .then().statusCode(403);

        // Reading the runs is what the permission is for, and stays.
        given().filter(session).when().get("/admin/reconciliations").then().statusCode(200);
    }

    @Test
    void escrowManager_cannotRecoverPaymentsThroughTheApi() {
        Role role = new Role();
        role.setName("ESCROW_ONLY_" + SEQ.incrementAndGet());
        role.setLabel("Escrow manager");
        role.setPermissions(Set.of(Permission.ESCROW_VIEW, Permission.ESCROW_MANAGE));
        roleRepository.save(role);
        Operator operator = seed("AUDITOR");
        operator.setRole(role);
        operatorRepository.save(operator);

        var start = given().contentType(ContentType.JSON)
                .body(Map.of("clientId", "escrow-only", "deviceName", "escrow-only"))
                .when().post("/api/device/code").then().statusCode(200).extract().jsonPath();
        deviceAuthService.authorize(start.getString("userCode"), operator);
        String token = given().contentType(ContentType.JSON)
                .body(Map.of("deviceCode", start.getString("deviceCode")))
                .when().post("/api/device/token").then().statusCode(200).extract().path("accessToken");

        given().contentType(ContentType.JSON).header("Authorization", "Bearer " + token)
                .body(Map.of("period", "2026-06-25", "credits", List.of()))
                .when().post("/api/escrow-accounts/no-such-escrow/reconciliations")
                .then().statusCode(403);
    }

    // ------------------------------------------------------- finding 5: the second factor

    @Test
    void repeatedWrongMfaCodes_lockTheAccount_andAreAudited() {
        Operator operator = seed("OPERATOR");
        String wrong = wrongCode(operator.getMfaSecret());
        long auditedBefore = auditEventRepository.countByEventTypeStartingWith("AUTH_MFA_FAILED");

        for (int i = 0; i < properties.maxFailedAttempts(); i++) {
            assertThat(operatorService.verifyMfa(operator.getUsername(), wrong)).isFalse();
        }

        assertThat(reload(operator).isLocked()).isTrue();
        assertThat(auditEventRepository.countByEventTypeStartingWith("AUTH_MFA_FAILED") - auditedBefore)
                .isEqualTo(properties.maxFailedAttempts().longValue());
        // Locked means locked: the right code no longer helps until the lock expires.
        assertThat(operatorService.verifyMfa(operator.getUsername(), totp(operator.getMfaSecret()))).isFalse();
    }

    @Test
    void passingThePasswordStepAgain_doesNotForgiveWrongMfaCodes() {
        Operator operator = seed("OPERATOR");
        String wrong = wrongCode(operator.getMfaSecret());
        var passwordOk = new AuthenticationSuccessEvent(
                new UsernamePasswordAuthenticationToken(operator.getUsername(), "n/a", List.of()));

        // An attacker who holds the password can pass the password step as often as it likes.
        for (int i = 0; i < properties.maxFailedAttempts(); i++) {
            operatorService.verifyMfa(operator.getUsername(), wrong);
            if (i < properties.maxFailedAttempts() - 1) {
                publisher.publishEvent(passwordOk);
            }
        }

        assertThat(reload(operator).isLocked()).isTrue();
    }

    @Test
    void anAcceptedMfaCode_isNotAcceptedTwice() {
        Operator operator = seed("OPERATOR");
        String code = totp(operator.getMfaSecret());

        assertThat(operatorService.verifyMfa(operator.getUsername(), code)).isTrue();
        assertThat(operatorService.verifyMfa(operator.getUsername(), code)).isFalse();
    }

    @Test
    void wrongMfaCodes_endThePasswordOnlySessionOnceTheAccountLocks() {
        Operator operator = seed("ADMIN");
        SessionFilter session = passwordOnly(operator);
        String csrf = csrfFrom(given().filter(session).get("/mfa").asString());
        String wrong = wrongCode(operator.getMfaSecret());

        for (int i = 0; i < properties.maxFailedAttempts(); i++) {
            given().filter(session).formParam("code", wrong).formParam("_csrf", csrf).when().post("/mfa");
        }

        given().filter(session).redirects().follow(false)
                .when().get("/mfa")
                .then().statusCode(302).header("Location", containsString("/login"));
    }

    // ------------------------------------- finding 7: decisions reach the session already open

    @Test
    void disablingAnOperator_endsTheirOpenSession() {
        Operator operator = seed("ADMIN");
        SessionFilter session = fullLogin(operator);
        given().filter(session).when().get("/admin/charges").then().statusCode(200);

        Operator stored = reload(operator);
        stored.setEnabled(false);
        operatorRepository.save(stored);

        given().filter(session).redirects().follow(false)
                .when().get("/admin/charges")
                .then().statusCode(302).header("Location", containsString("/login"));
        // And it is over, not paused: enabling the account again does not revive the session.
        stored = reload(operator);
        stored.setEnabled(true);
        operatorRepository.save(stored);
        given().filter(session).redirects().follow(false)
                .when().get("/admin/charges")
                .then().statusCode(302).header("Location", containsString("/login"));
    }

    @Test
    void changingAnOperatorsRole_takesEffectOnTheirOpenSession() {
        Operator operator = seed("ADMIN");
        SessionFilter session = fullLogin(operator);
        given().filter(session).when().get("/admin/operators").then().statusCode(200);

        Operator stored = reload(operator);
        stored.setRole(roleRepository.findByName("AUDITOR").orElseThrow());
        operatorRepository.save(stored);

        // The session was built with ADMIN's permissions. It must not go on using them.
        given().filter(session).redirects().follow(false)
                .when().get("/admin/operators")
                .then().statusCode(302).header("Location", containsString("/login"));
    }
}
