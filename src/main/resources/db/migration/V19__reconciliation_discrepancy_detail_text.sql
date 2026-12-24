-- The detail of a discrepancy carries whatever explains it, including the message of a recovery
-- that failed, and that has no fixed length. At varchar(512) one long message failed the insert of
-- every discrepancy of the run at its end, after its recoveries had already committed.
alter table reconciliation_discrepancy alter column detail type text;
