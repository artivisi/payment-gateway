package com.artivisi.paymentgateway.config;

import com.artivisi.paymentgateway.entity.Permission;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Holds every operator session against the account as it is now, then enforces the post-login
 * step-up.
 *
 * <p><b>The account as it is now.</b> A session is built once, at the password step, from the
 * account's enabled flag and its role's permissions. An administrator who disables the account or
 * changes its role afterwards has decided something about that person, not about their next login,
 * so a session that no longer matches the account is ended here: the account is gone or disabled,
 * its permissions differ from the ones the session carries, or it is locked and the session has not
 * yet passed the second factor (which is the session of whoever was guessing codes). A session that
 * has passed the second factor survives a lock: locking takes only a username and wrong guesses, and
 * must not be a way for a stranger to throw a working operator out.
 *
 * <p><b>Step-up.</b> Before any {@code /admin} or {@code /device} access: a forced password change,
 * then MFA enrolment, then a per-session MFA verification. {@code /device} is included because
 * approving a device code mints a bearer token with the operator's permissions; reachable with a
 * password alone, it was a way round the second factor. The step pages live outside both prefixes
 * so they stay reachable, and are covered by the first check only.
 */
public class AdminAccessGuardFilter extends OncePerRequestFilter {

    public static final String MFA_VERIFIED = "MFA_VERIFIED";

    private static final Set<String> STEP_PAGES = Set.of("/change-password", "/mfa", "/mfa/enroll");
    private static final Set<String> PERMISSION_NAMES = Arrays.stream(Permission.values())
            .map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());

    private final OperatorDetailsService operators;

    public AdminAccessGuardFilter(OperatorDetailsService operators) {
        this.operators = operators;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = RequestPath.of(request);
        boolean stepUpRequired = path.startsWith("/admin") || path.startsWith("/device");
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if ((stepUpRequired || STEP_PAGES.contains(path))
                && auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            HttpSession session = request.getSession(false);
            boolean mfaVerified = session != null && Boolean.TRUE.equals(session.getAttribute(MFA_VERIFIED));
            Optional<OperatorDetailsService.Access> access = operators.currentAccess(auth.getName());
            if (access.isEmpty() || !stillValid(access.get(), auth, mfaVerified)) {
                if (session != null) {
                    session.invalidate();
                }
                SecurityContextHolder.clearContext();
                response.sendRedirect(request.getContextPath() + "/login");
                return;
            }
            if (stepUpRequired) {
                String redirect = stepFor(access.get(), mfaVerified);
                if (redirect != null) {
                    response.sendRedirect(request.getContextPath() + redirect);
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    private static boolean stillValid(OperatorDetailsService.Access access, Authentication auth, boolean mfaVerified) {
        if (!access.enabled()) {
            return false;
        }
        if (access.locked() && !mfaVerified) {
            return false;
        }
        // Permissions only. The framework adds authorities of its own to an authentication (which
        // factors it passed), and those are not something a role grants or an administrator edits.
        Set<String> carried = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(PERMISSION_NAMES::contains)
                .collect(Collectors.toSet());
        return carried.equals(access.authorities());
    }

    private static String stepFor(OperatorDetailsService.Access access, boolean mfaVerified) {
        if (access.mustChangePassword()) {
            return "/change-password";
        }
        if (!access.mfaEnabled()) {
            return "/mfa/enroll";
        }
        if (!mfaVerified) {
            return "/mfa";
        }
        return null;
    }
}
