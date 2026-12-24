package com.artivisi.paymentgateway.config;

import com.artivisi.paymentgateway.adapter.spi.BankAdapter;
import com.artivisi.paymentgateway.adapter.spi.BankAdapterRegistry;
import com.artivisi.paymentgateway.repository.BankIpRuleRepository;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.CrossOriginEmbedderPolicyHeaderWriter;
import org.springframework.security.web.header.writers.CrossOriginOpenerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * Admin-UI authentication + RBAC (PCI Req 7/8). {@code /admin} requires an authenticated operator and
 * the appropriate role.
 *
 * <p>What stays open here is only what authenticates itself: bank callbacks ({@code /api/bank/**},
 * {@code /ws/**}) by signature and IP allowlist, the Consumer API ({@code /api/charges/**}) by client
 * id and secret, the device flow because it is how a token is obtained, and health.
 *
 * <p>The management APIs under {@code /api/escrow-accounts} and {@code /api/consumers} are NOT in that
 * set, though a blanket {@code /api/**} rule once put them there. Until 2026-08-25 the escrow
 * configuration and the consumer registry were readable by anyone on the internet, and the
 * escrow-create handler was reachable. They are the admin screens' own endpoints and now require the
 * same permissions, carried by a device token.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data:; object-src 'none'; "
            + "base-uri 'self'; form-action 'self'; frame-ancestors 'none'";

    /** Nothing in the admin UI uses a device feature; the clipboard write is not governed by this header. */
    static final String PERMISSIONS_POLICY =
            "camera=(), microphone=(), geolocation=(), payment=(), usb=(), accelerometer=(), gyroscope=(), magnetometer=()";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, OperatorDetailsService operatorDetailsService,
                                                   DeviceTokenAuthenticationFilter deviceTokenFilter)
            throws Exception {
        AdminAccessGuardFilter guard = new AdminAccessGuardFilter(operatorDetailsService);
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/login", "/css/**", "/js/**", "/img/**", "/favicon.ico").permitAll()
                        // Error dispatch. Without this, a request that never reaches its handler —
                        // wrong method, empty body, unknown path — is forwarded to /error, which
                        // then requires authentication and answers 302 to the login page. A bank
                        // integrating against a callback endpoint gets a redirect where it should
                        // get the error, which is undiagnosable from their side and reads as "the
                        // endpoint moved". Spring Boot's defaults keep the message and stack trace
                        // out of the response, so permitting it exposes nothing.
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        // Device flow: how a CLI OBTAINS a token, so it cannot itself require one.
                        .requestMatchers("/api/device/**").permitAll()
                        // Operator-facing API, authenticated by a device token (RFC 8628) carrying the
                        // owning operator's permissions.
                        .requestMatchers("/api/analysis-reports/**").hasAuthority("ANALYSIS_VIEW")
                        // Management APIs. These are the admin screens' own endpoints, not bank
                        // traffic, and they carry no signature or client key of their own — the
                        // blanket /api/** rule below swept them in, and until 2026-08-25 anyone on
                        // the internet could read the escrow configuration and the consumer registry
                        // and reach the escrow-create handler. Same permissions as the screens.
                        // Running a reconciliation through the API always recovers: it creates
                        // payments and forwards webhooks. That is not managing an escrow.
                        .requestMatchers(HttpMethod.POST, "/api/escrow-accounts/*/reconciliations/**")
                        .hasAuthority("RECONCILIATION_MANAGE")
                        .requestMatchers(HttpMethod.POST, "/api/escrow-accounts/**").hasAuthority("ESCROW_MANAGE")
                        .requestMatchers("/api/escrow-accounts/**").hasAuthority("ESCROW_VIEW")
                        .requestMatchers(HttpMethod.POST, "/api/consumers/**").hasAuthority("CONSUMER_MANAGE")
                        .requestMatchers("/api/consumers/**").hasAuthority("CONSUMER_VIEW")
                        // Bank callbacks + Consumer API authenticate themselves (signature / client key / IP).
                        .requestMatchers("/api/**", "/ws/**").permitAll()
                        // Post-login step-up pages: any authenticated operator (incl. pre-MFA).
                        .requestMatchers("/change-password", "/mfa", "/mfa/enroll").authenticated()
                        // Permission-based RBAC (feature -> permission). View vs manage split where it matters.
                        .requestMatchers("/admin/operators/**").hasAuthority("OPERATOR_MANAGE")
                        // A device token acts as its operator, so revoking one is operator management.
                        .requestMatchers("/admin/device-tokens/**").hasAuthority("OPERATOR_MANAGE")
                        .requestMatchers("/admin/roles/**").hasAuthority("ROLE_MANAGE")
                        .requestMatchers("/admin/bank-ip-rules/**").hasAuthority("BANK_IP_MANAGE")
                        .requestMatchers(HttpMethod.POST, "/admin/escrow-accounts/**").hasAuthority("ESCROW_MANAGE")
                        .requestMatchers("/admin/escrow-accounts/**").hasAuthority("ESCROW_VIEW")
                        .requestMatchers(HttpMethod.POST, "/admin/consumers/*/webhook/**").hasAuthority("WEBHOOK_MANAGE")
                        .requestMatchers(HttpMethod.POST, "/admin/consumers/**").hasAuthority("CONSUMER_MANAGE")
                        .requestMatchers("/admin/consumers/**").hasAuthority("CONSUMER_VIEW")
                        .requestMatchers(HttpMethod.POST, "/admin/webhooks/**").hasAuthority("WEBHOOK_MANAGE")
                        .requestMatchers("/admin/webhooks/**").hasAuthority("WEBHOOK_VIEW")
                        .requestMatchers("/admin/charges/**").hasAuthority("CHARGE_VIEW")
                        .requestMatchers("/admin/payments/**").hasAuthority("PAYMENT_VIEW")
                        // An import recovers unless told not to, so every POST here can end in a
                        // payment. Reading the runs must not carry that.
                        .requestMatchers(HttpMethod.POST, "/admin/reconciliations/**")
                        .hasAuthority("RECONCILIATION_MANAGE")
                        .requestMatchers("/admin/reconciliations/**").hasAuthority("RECONCILIATION_VIEW")
                        .requestMatchers("/admin/audit/**").hasAuthority("AUDIT_VIEW")
                        .requestMatchers("/admin/analysis/**").hasAuthority("ANALYSIS_VIEW")
                        // Approving a device is a normal operator action; the token it mints inherits
                        // that operator's permissions and no more. AdminAccessGuardFilter requires the
                        // full step-up here as it does for /admin.
                        .requestMatchers("/device", "/device/**").authenticated()
                        // Dashboard + any other admin path: just an authenticated operator.
                        .requestMatchers("/admin", "/admin/").authenticated()
                        .requestMatchers("/admin/**").authenticated()
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        .defaultSuccessUrl("/admin", true)
                        .failureUrl("/login?error")
                        .permitAll())
                .logout(logout -> logout
                        .logoutSuccessUrl("/login?logout")
                        .permitAll())
                // Bank callbacks / Consumer API are not browser forms and carry no CSRF token.
                // An API caller with no/blank credentials must get 401, not a 302 to the HTML login
                // page — a CLI cannot follow that, and a redirect reads as "endpoint moved".
                // The second mapping is NOT redundant: with only the /api/ mapping registered,
                // DelegatingAuthenticationEntryPoint falls back to the FIRST registered entry point
                // for everything else, which sent browsers a bare 401 instead of the login page.
                .exceptionHandling(ex -> ex
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                request -> request.getRequestURI().startsWith("/api/"))
                        .defaultAuthenticationEntryPointFor(
                                new LoginUrlAuthenticationEntryPoint("/login"),
                                AnyRequestMatcher.INSTANCE))
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**", "/ws/**"))
                // Scripts only from this origin, nothing inline: the templates attach behaviour by
                // data- attribute (static/js/admin.js). Inline styles stay allowed — the charts size
                // their bars with one, and htmx adds its indicator rule that way. frame-ancestors
                // repeats X-Frame-Options for browsers that read only the policy.
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .permissionsPolicyHeader(permissions -> permissions.policy(PERMISSIONS_POLICY))
                        .crossOriginOpenerPolicy(coop -> coop.policy(
                                CrossOriginOpenerPolicyHeaderWriter.CrossOriginOpenerPolicy.SAME_ORIGIN))
                        .crossOriginEmbedderPolicy(coep -> coep.policy(
                                CrossOriginEmbedderPolicyHeaderWriter.CrossOriginEmbedderPolicy.REQUIRE_CORP))
                        .crossOriginResourcePolicy(corp -> corp.policy(
                                CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy.SAME_ORIGIN)))
                // Bearer tokens are stateless: resolve one before the session filter so an API call
                // never depends on a session, and a browser session never grants API access.
                .addFilterBefore(deviceTokenFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(guard, AuthorizationFilter.class);
        return http.build();
    }

    /**
     * Registers the per-provider bank IP allowlist on the bank-callback paths only.
     *
     * <p>The paths come from the adapters this build has, not from a list written here. {@code
     * /api/bank/*} stays as the conventional namespace, and anything outside it — a SOAP endpoint
     * under {@code /ws}, say — is added because its adapter declares where the bank reaches it.
     * Hardcoding them meant an adapter in a private assembly served traffic the allowlist never saw.
     */
    @Bean
    public FilterRegistrationBean<BankIpAllowlistFilter> bankIpAllowlistFilter(
            BankIpRuleRepository repository, BankAdapterRegistry adapters) {
        FilterRegistrationBean<BankIpAllowlistFilter> registration =
                new FilterRegistrationBean<>(new BankIpAllowlistFilter(repository, adapters));
        registration.addUrlPatterns("/api/bank/*");
        adapters.adapters().values().stream()
                .map(BankAdapter::inboundPath)
                .filter(path -> !path.startsWith("/api/bank/"))
                .forEach(path -> registration.addUrlPatterns(path, path + "/*"));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }
}
