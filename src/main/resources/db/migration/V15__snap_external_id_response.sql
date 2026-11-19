-- An X-EXTERNAL-ID claim is now written in the same transaction as the work it guards, together with
-- what that work answered. A repeated request can then be told apart from a different one reusing the
-- id (request_hash), and, for a bank whose profile asks for it, answered with the recorded response.
--
-- Nullable: rows written before this version recorded neither, and nothing can be recovered for them.
-- They are per-day claims, so they stop mattering the day after deployment; a repeat of one is treated
-- as a different request (refused as a conflict), which is what the old code did for every repeat.
alter table snap_external_id add column request_hash    varchar(64);
alter table snap_external_id add column response_status integer;
alter table snap_external_id add column response_body   text;
