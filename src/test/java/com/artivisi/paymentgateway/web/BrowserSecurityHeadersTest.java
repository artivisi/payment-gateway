package com.artivisi.paymentgateway.web;

import com.artivisi.paymentgateway.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The admin UI tells the browser to run only scripts served from this origin, and the templates
 * carry no script the policy would then refuse.
 *
 * <p>The two halves are one rule. A policy with inline script left in the pages breaks the page
 * that carries it, silently, for whoever opens it next; inline script without the policy is what
 * makes any reflected value an injection.
 */
class BrowserSecurityHeadersTest extends AbstractIntegrationTest {

    @Test
    void theLoginPageCarriesTheScriptPolicy() {
        given().when().get("/login").then().statusCode(200)
                .header("Content-Security-Policy", containsString("script-src 'self'"))
                .header("Content-Security-Policy", containsString("default-src 'self'"))
                .header("Content-Security-Policy", containsString("object-src 'none'"))
                .header("Content-Security-Policy", containsString("frame-ancestors 'none'"))
                .header("Content-Security-Policy", containsString("form-action 'self'"))
                .header("Content-Security-Policy", containsString("base-uri 'self'"));
    }

    @Test
    void theLoginPageSwitchesOffDeviceFeaturesAndIsolatesItsOrigin() {
        given().when().get("/login").then().statusCode(200)
                .header("Permissions-Policy", containsString("camera=()"))
                .header("Permissions-Policy", containsString("geolocation=()"))
                .header("Cross-Origin-Opener-Policy", equalTo("same-origin"))
                .header("Cross-Origin-Embedder-Policy", equalTo("require-corp"))
                .header("Cross-Origin-Resource-Policy", equalTo("same-origin"));
    }

    @Test
    void theSharedScriptIsServed() {
        given().when().get("/js/admin.js").then().statusCode(200);
    }

    @Test
    void noTemplateCarriesScriptThePolicyRefuses() throws IOException {
        Pattern inlineScript = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
        Pattern inlineHandler = Pattern.compile("\\s(?:th:)?on[a-z]+\\s*=|\\shx-on[:\\w-]*\\s*=|javascript:",
                Pattern.CASE_INSENSITIVE);
        List<Path> templates;
        try (Stream<Path> walk = Files.walk(Path.of("src/main/resources/templates"))) {
            templates = walk.filter(p -> p.toString().endsWith(".html")).toList();
        }
        assertThat(templates).isNotEmpty();
        for (Path template : templates) {
            String html = Files.readString(template);
            assertThat(inlineScript.matcher(html).find())
                    .as("%s has an inline <script>; put it in static/js/admin.js", template).isFalse();
            assertThat(inlineHandler.matcher(html).find())
                    .as("%s has an inline event handler; use a data- attribute handled in admin.js", template)
                    .isFalse();
        }
    }
}
