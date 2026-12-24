package com.artivisi.paymentgateway.config;

import com.artivisi.paymentgateway.entity.Operator;
import com.artivisi.paymentgateway.repository.OperatorRepository;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Loads {@link Operator}s for Spring Security. Authorities are the operator's role's effective
 * <b>permissions</b> (not the role name) — every authorization check is permission-based.
 */
@Service
public class OperatorDetailsService implements UserDetailsService {

    private final OperatorRepository repository;

    public OperatorDetailsService(OperatorRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        Operator operator = repository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("Unknown operator"));
        List<SimpleGrantedAuthority> authorities = operator.getRole().effectivePermissions().stream()
                .map(permission -> new SimpleGrantedAuthority(permission.name()))
                .toList();
        return User.withUsername(operator.getUsername())
                .password(operator.getPasswordHash())
                .authorities(authorities)
                .disabled(!operator.isEnabled())
                .accountLocked(operator.isLocked())
                .build();
    }

    /**
     * What the operator is allowed right now, as opposed to what they were allowed when they logged
     * in. A session copies the account's state once; this is the state to hold it against on every
     * request, so that disabling an account or changing its role does not wait for a logout.
     */
    @Transactional(readOnly = true)
    public Optional<Access> currentAccess(String username) {
        return repository.findByUsername(username).map(operator -> new Access(
                operator.isEnabled(),
                operator.isLocked(),
                operator.isMustChangePassword(),
                operator.isMfaEnabled(),
                operator.getRole().effectivePermissions().stream().map(Enum::name).collect(Collectors.toSet())));
    }

    public record Access(boolean enabled, boolean locked, boolean mustChangePassword, boolean mfaEnabled,
                         Set<String> authorities) {
    }
}
