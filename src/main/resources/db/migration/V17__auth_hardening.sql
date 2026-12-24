-- Second-factor lockout and replay protection.
--
-- failed_attempts counts wrong passwords and is cleared by a right one. A wrong TOTP code needs a
-- counter of its own: whoever is guessing codes already holds the password, so a counter the
-- password step resets is one the attacker resets at will.
alter table operator add column mfa_failed_attempts integer;
update operator set mfa_failed_attempts = 0;
alter table operator alter column mfa_failed_attempts set not null;

-- The RFC 6238 time step of the last accepted code. A code at or before it is refused, so a code
-- read over a shoulder or off the wire cannot be used again inside its validity window.
-- Null until the operator's first verification.
alter table operator add column mfa_last_time_step bigint;

-- Running a reconciliation creates payments when it recovers, so it is no longer covered by the
-- permission to read reconciliation runs. The built-in OPERATOR role keeps the ability it had;
-- AUDITOR, a read-only role, loses it. ADMIN holds every permission. Custom roles are not
-- touched: an administrator grants RECONCILIATION_MANAGE where it is wanted.
insert into role_permission (role_id, permission)
select r.id, 'RECONCILIATION_MANAGE' from role r where r.name = 'OPERATOR'
  and not exists (select 1 from role_permission rp
                  where rp.role_id = r.id and rp.permission = 'RECONCILIATION_MANAGE');
