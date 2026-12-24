package com.artivisi.paymentgateway.service;

import com.artivisi.paymentgateway.config.AdminSecurityProperties;
import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.entity.Role;
import com.artivisi.paymentgateway.exception.DuplicateException;
import com.artivisi.paymentgateway.exception.NotFoundException;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import com.artivisi.paymentgateway.repository.RoleRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.OptionalLong;

/** Operator account lifecycle: bootstrap, CRUD, password change, and TOTP MFA enrolment/verification. */
@Service
public class OperatorService {

    private static final Logger log = LoggerFactory.getLogger(OperatorService.class);
    private static final int MIN_PASSWORD_LENGTH = 12; // PCI Req 8.3.6

    private final OperatorRepository repository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final TotpService totpService;
    private final AuditService auditService;
    private final AdminSecurityProperties properties;

    public OperatorService(OperatorRepository repository, RoleRepository roleRepository,
                           PasswordEncoder passwordEncoder, TotpService totpService,
                           AuditService auditService, AdminSecurityProperties properties) {
        this.repository = repository;
        this.roleRepository = roleRepository;
        this.passwordEncoder = passwordEncoder;
        this.totpService = totpService;
        this.auditService = auditService;
        this.properties = properties;
    }

    /** Seed the first ADMIN from required config when the table is empty (fail-loud config, forced change). */
    @Transactional
    public void seedBootstrapAdminIfEmpty() {
        if (repository.count() > 0) {
            return;
        }
        AdminSecurityProperties.Bootstrap bootstrap = properties.bootstrap();
        Operator admin = new Operator();
        admin.setUsername(bootstrap.username());
        admin.setPasswordHash(passwordEncoder.encode(bootstrap.password()));
        admin.setFullName("Bootstrap Administrator");
        admin.setRole(roleRepository.findByName("ADMIN")
                .orElseThrow(() -> new IllegalStateException("ADMIN role not seeded (migration V7)")));
        admin.setEnabled(true);
        admin.setFailedAttempts(0);
        admin.setMfaEnabled(false);
        admin.setMfaFailedAttempts(0);
        admin.setMustChangePassword(true);
        repository.save(admin);
        log.warn("Seeded bootstrap ADMIN operator '{}' (must change password + enrol MFA on first login).",
                bootstrap.username());
        auditService.recordAs(bootstrap.username(), "OPERATOR_BOOTSTRAPPED", "Operator", admin.getId(), "initial admin");
    }

    @Transactional(readOnly = true)
    public List<Operator> list() {
        return repository.findAllByOrderByUsernameAsc();
    }

    @Transactional(readOnly = true)
    public Operator getByUsername(String username) {
        return require(username);
    }

    @Transactional(readOnly = true)
    public Operator get(String id) {
        return repository.findById(id).orElseThrow(() -> new NotFoundException("Operator not found: " + id));
    }

    @Transactional
    public Operator create(String username, String fullName, String roleId, String initialPassword) {
        if (repository.existsByUsername(username)) {
            throw new DuplicateException("Operator username already exists: " + username);
        }
        validatePassword(initialPassword);
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new NotFoundException("Role not found: " + roleId));
        Operator op = new Operator();
        op.setUsername(username);
        op.setFullName(fullName);
        op.setRole(role);
        op.setPasswordHash(passwordEncoder.encode(initialPassword));
        op.setEnabled(true);
        op.setFailedAttempts(0);
        op.setMfaEnabled(false);
        op.setMfaFailedAttempts(0);
        op.setMustChangePassword(true);
        Operator saved = repository.save(op);
        auditService.record("OPERATOR_CREATED", "Operator", saved.getId(),
                "username=" + username + " role=" + role.getName());
        return saved;
    }

    @Transactional
    public Operator update(String id, String fullName, String roleId) {
        Operator op = get(id);
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new NotFoundException("Role not found: " + roleId));
        op.setFullName(fullName);
        op.setRole(role);
        Operator saved = repository.save(op);
        auditService.record("OPERATOR_UPDATED", "Operator", saved.getId(),
                "username=" + op.getUsername() + " role=" + role.getName());
        return saved;
    }

    @Transactional
    public void setEnabled(String id, boolean enabled) {
        Operator op = get(id);
        op.setEnabled(enabled);
        repository.save(op);
        auditService.record(enabled ? "OPERATOR_ENABLED" : "OPERATOR_DISABLED", "Operator", id,
                "username=" + op.getUsername());
    }

    /** Admin reset: set a temporary password and force a change on next login. */
    @Transactional
    public void resetPassword(String id, String temporaryPassword) {
        validatePassword(temporaryPassword);
        Operator op = get(id);
        op.setPasswordHash(passwordEncoder.encode(temporaryPassword));
        op.setMustChangePassword(true);
        op.setFailedAttempts(0);
        op.setMfaFailedAttempts(0);
        op.setLockedUntil(null);
        repository.save(op);
        auditService.record("OPERATOR_PASSWORD_RESET", "Operator", id, "username=" + op.getUsername());
    }

    /** Admin reset of a lost authenticator: clears MFA so the operator re-enrols on next login. */
    @Transactional
    public void resetMfa(String id) {
        Operator op = get(id);
        op.setMfaEnabled(false);
        op.setMfaSecret(null);
        op.setMfaFailedAttempts(0);
        op.setMfaLastTimeStep(null);
        repository.save(op);
        auditService.record("OPERATOR_MFA_RESET", "Operator", id, "username=" + op.getUsername());
    }

    @Transactional
    public void changeOwnPassword(String username, String currentPassword, String newPassword) {
        Operator op = require(username);
        if (!passwordEncoder.matches(currentPassword, op.getPasswordHash())) {
            throw new IllegalArgumentException("Current password is incorrect.");
        }
        validatePassword(newPassword);
        if (passwordEncoder.matches(newPassword, op.getPasswordHash())) {
            throw new IllegalArgumentException("New password must differ from the current one.");
        }
        op.setPasswordHash(passwordEncoder.encode(newPassword));
        op.setMustChangePassword(false);
        repository.save(op);
        auditService.recordAs(username, "OPERATOR_PASSWORD_CHANGED", "Operator", op.getId(), null);
    }

    /**
     * Verify the first code against a pending secret and persist enrolment.
     *
     * <p>Only for an operator who has no second factor yet. Enrolment is reachable with a password
     * alone — it has to be, the operator has nothing else at that point — so if it also replaced an
     * existing secret, a stolen password would be enough to swap the victim's authenticator for the
     * thief's. A lost authenticator is an administrator's reset, which is audited under their name.
     */
    @Transactional
    public boolean completeMfaEnrolment(String username, String pendingSecret, String code) {
        Operator op = lock(username);
        if (op.isMfaEnabled()) {
            throw new IllegalStateException("Operator " + username
                    + " already has MFA enrolled; an administrator must reset it before a new enrolment.");
        }
        OptionalLong step = totpService.matchingTimeStep(pendingSecret, code);
        if (step.isEmpty()) {
            return false;
        }
        op.setMfaSecret(pendingSecret);
        op.setMfaEnabled(true);
        op.setMfaFailedAttempts(0);
        op.setMfaLastTimeStep(step.getAsLong());
        op.setLastLoginAt(Instant.now());
        repository.save(op);
        auditService.recordAs(username, "OPERATOR_MFA_ENROLLED", "Operator", op.getId(), null);
        return true;
    }

    /**
     * The second factor. A wrong code is counted, audited, and locks the account at the same
     * threshold as wrong passwords: six digits with three valid at any moment is a search an
     * unthrottled client finishes in under an hour. A code is accepted once — its time step is
     * recorded, and that step or any earlier one is refused afterwards.
     */
    @Transactional
    public boolean verifyMfa(String username, String code) {
        Operator op = lock(username);
        if (!op.isEnabled() || op.isLocked()) {
            auditService.recordAs(username, "AUTH_MFA_FAILED", "Operator", op.getId(),
                    op.isEnabled() ? "account locked" : "account disabled");
            return false;
        }
        OptionalLong step = totpService.matchingTimeStep(op.getMfaSecret(), code);
        if (step.isEmpty()) {
            registerMfaFailure(op, "wrong code");
            return false;
        }
        if (op.getMfaLastTimeStep() != null && step.getAsLong() <= op.getMfaLastTimeStep()) {
            registerMfaFailure(op, "code already used");
            return false;
        }
        op.setMfaFailedAttempts(0);
        op.setMfaLastTimeStep(step.getAsLong());
        op.setLastLoginAt(Instant.now());
        repository.save(op);
        auditService.recordAs(username, "AUTH_MFA_VERIFIED", "Operator", op.getId(), null);
        return true;
    }

    private void registerMfaFailure(Operator op, String reason) {
        op.setMfaFailedAttempts(op.getMfaFailedAttempts() + 1);
        auditService.recordAs(op.getUsername(), "AUTH_MFA_FAILED", "Operator", op.getId(), reason);
        if (op.getMfaFailedAttempts() >= properties.maxFailedAttempts()) {
            op.setLockedUntil(Instant.now().plus(properties.lockMinutes(), ChronoUnit.MINUTES));
            auditService.recordAs(op.getUsername(), "AUTH_ACCOUNT_LOCKED", "Operator", op.getId(),
                    "locked after " + op.getMfaFailedAttempts() + " wrong MFA codes");
            // The lock is the penalty. Carrying the count past it would lock the operator again on
            // their first mistyped code after the window, for another full window.
            op.setMfaFailedAttempts(0);
        }
        repository.save(op);
    }

    private Operator lock(String username) {
        return repository.lockByUsername(username)
                .orElseThrow(() -> new NotFoundException("Operator not found: " + username));
    }

    private Operator require(String username) {
        return repository.findByUsername(username)
                .orElseThrow(() -> new NotFoundException("Operator not found: " + username));
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
    }
}
