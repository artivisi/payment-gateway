-- Inquiry and payment accept a number in either form a payer was given: the VA number, or the
-- interbank form used from another bank. One lookup matches both columns.
create index idx_va_escrow_interbank_number
    on virtual_account (id_escrow_account, interbank_va_number)
    where interbank_va_number is not null;

-- Every generation of a reused number is read on each inquiry and payment (idempotency spans
-- generations). The only index on the number so far was the partial ACTIVE-only unique one, which
-- cannot serve that read.
create index idx_va_escrow_number
    on virtual_account (id_escrow_account, va_number);
