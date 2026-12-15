-- How a run's credits arrived, and why a failed one failed. A pull happens unattended, so its failure
-- has to be a row somebody can see: otherwise a night the bank was unreachable looks like a night
-- with nothing to report.
alter table reconciliation_run add column source varchar(20);
update reconciliation_run set source = 'IMPORT';
alter table reconciliation_run alter column source set not null;

alter table reconciliation_run add column error text;
