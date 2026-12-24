package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import com.artivisi.paymentgateway.dto.ChargeAccountRequest;
import com.artivisi.paymentgateway.dto.ConsumerRequest;
import com.artivisi.paymentgateway.dto.CreateChargeRequest;
import com.artivisi.paymentgateway.dto.EscrowAccountRequest;
import com.artivisi.paymentgateway.entity.AuthScheme;
import com.artivisi.paymentgateway.entity.ChargeType;
import com.artivisi.paymentgateway.entity.Consumer;
import com.artivisi.paymentgateway.entity.ConsumerStatus;
import com.artivisi.paymentgateway.entity.EscrowAccount;
import com.artivisi.paymentgateway.entity.EscrowEnvironment;
import com.artivisi.paymentgateway.entity.HostingModel;
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.PayerPadding;
import com.artivisi.paymentgateway.entity.TransportProtocol;
import com.artivisi.paymentgateway.entity.VaAllocationStrategy;
import com.artivisi.paymentgateway.repository.EscrowAccountRepository;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import com.artivisi.paymentgateway.service.ChargeService;
import com.artivisi.paymentgateway.service.ConsumerService;
import com.artivisi.paymentgateway.service.EscrowAccountService;
import com.artivisi.paymentgateway.service.TotpService;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.time.SystemTimeProvider;
import io.restassured.filter.session.SessionFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The escrow the layout rules were written for: one that has VAs but whose layout was never
 * recorded, because it predates the gateway allocating numbers. The service keeps its layout
 * editable so an operator can record it; the form has to offer every field that takes.
 */
class EscrowEditLegacyLayoutHttpTest extends AbstractIntegrationTest {

    private static final String PASS = "legacy-layout-pass-1";
    private static final Pattern CSRF_FIELD = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"");

    @Autowired OperatorRepository operatorRepository;
    @Autowired RoleRepository roleRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TotpService totpService;
    @Autowired EscrowAccountService escrowService;
    @Autowired EscrowAccountRepository escrowRepository;
    @Autowired ConsumerService consumerService;
    @Autowired ChargeService chargeService;

    private static String csrfFrom(String html) {
        Matcher m = CSRF_FIELD.matcher(html);
        if (!m.find()) {
            throw new IllegalStateException("no _csrf field in page");
        }
        return m.group(1);
    }

    private SessionFilter loginAsAdmin() throws Exception {
        Operator o = new Operator();
        o.setUsername("legacy-layout-admin");
        o.setPasswordHash(passwordEncoder.encode(PASS));
        o.setFullName("Legacy Layout Admin");
        o.setRole(roleRepository.findByName("ADMIN").orElseThrow());
        o.setEnabled(true);
        o.setMfaEnabled(true);
        o.setMfaSecret(totpService.generateSecret());
        o.setMustChangePassword(false);
        o.setFailedAttempts(0);
        String secret = operatorRepository.save(o).getMfaSecret();

        SessionFilter session = new SessionFilter();
        given().filter(session).redirects().follow(false)
                .formParam("username", o.getUsername()).formParam("password", PASS)
                .formParam("_csrf", csrfFrom(given().filter(session).get("/login").asString()))
                .when().post("/login").then().statusCode(302);
        given().filter(session).redirects().follow(false)
                .formParam("code", new DefaultCodeGenerator().generate(secret,
                        Math.floorDiv(new SystemTimeProvider().getTime(), 30)))
                .formParam("_csrf", csrfFrom(given().filter(session).get("/mfa").asString()))
                .when().post("/mfa").then().statusCode(302);
        return session;
    }

    @Test
    void anEscrowWithVasAndNoRecordedLayout_offersEveryLayoutFieldForEditing() throws Exception {
        EscrowAccount escrow = escrowService.create(new EscrowAccountRequest("legacy-layout-escrow", "demo",
                HostingModel.SELF_HOSTED, TransportProtocol.REST_JSON, AuthScheme.PROPRIETARY,
                EscrowEnvironment.SANDBOX, null, null, null, null, null, null, null, null,
                "950900111", "Operator Settlement", "95099", "950", 10, null, null, null,
                VaAllocationStrategy.PAYER_ENCODED, 1, PayerPadding.RIGHT, "", java.util.Map.of()));
        Consumer consumer = consumerService.create(new ConsumerRequest(
                "legacy-layout-consumer", "Academic", "legacy-layout-client", "secret-legacy-layout",
                "https://hook.example/legacy-layout", ConsumerStatus.ACTIVE));
        chargeService.create(consumer, new CreateChargeRequest(
                "legacy-layout-ref", "Student", null, null, ChargeType.CLOSED, new BigDecimal("100000"), null,
                List.of(new ChargeAccountRequest(escrow.getCode())), null, null, "000001", "0"));
        // As V12 left the escrows that existed then: the strategy stated, the rest unknown.
        EscrowAccount stored = escrowRepository.findById(escrow.getId()).orElseThrow();
        stored.setSlotDigits(null);
        stored.setPayerPadding(null);
        stored.setInterbankPrefix(null);
        escrowRepository.save(stored);

        String form = given().filter(loginAsAdmin())
                .when().get("/admin/escrow-accounts/" + escrow.getId() + "/edit")
                .then().statusCode(200).extract().asString();

        // A field the form does not post is a field the save handler rejects as missing.
        assertThat(form).containsPattern("<select[^>]*name=\"allocationStrategy\"");
        assertThat(form).containsPattern("<select[^>]*name=\"payerPadding\"");
    }
}
