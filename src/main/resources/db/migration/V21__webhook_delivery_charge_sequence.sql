-- A charge's events are numbered in the order they happened, so that they can be delivered in that
-- order and a consumer can tell a gap from the payload. Rows that exist are numbered by when they
-- were queued; their stored payloads are left as sent and carry no sequence.

alter table webhook_delivery add column charge_sequence bigint;

update webhook_delivery d
   set charge_sequence = n.seq
  from (select id, row_number() over (partition by id_charge order by created_at, id) as seq
          from webhook_delivery) n
 where n.id = d.id;

alter table webhook_delivery alter column charge_sequence set not null;

-- Two events of one charge can never share a place; a writer that did not hold the charge's lock
-- fails here and not as a duplicate number at the consumer.
create unique index uq_webhook_charge_sequence on webhook_delivery (id_charge, charge_sequence);
