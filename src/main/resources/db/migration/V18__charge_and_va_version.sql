-- Optimistic-lock version on the two rows every payment, cancellation and expiry writes.
--
-- Each of those paths takes a row lock on the charge first, and that lock is what keeps them
-- correct. The version is what makes a path that forgets the lock fail instead of writing a
-- stale copy of the row over a committed payment, which is how a cancel racing a payment left an
-- accepted payment on a cancelled charge showing nothing paid.
alter table charge add column version bigint;
update charge set version = 0;
alter table charge alter column version set not null;

alter table virtual_account add column version bigint;
update virtual_account set version = 0;
alter table virtual_account alter column version set not null;
