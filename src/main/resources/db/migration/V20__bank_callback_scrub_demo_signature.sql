-- The callback recorder redacted one property name and read the indexed columns from two others,
-- all three belonging to a single bank. Every other adapter's messages were stored with the
-- signature as sent and with va_number and bank_reference null. Adapters now declare these names
-- (CallbackShape); this repairs the rows already stored for the one adapter this repository ships
-- that signs in the body. Rows of adapters built elsewhere are repaired where those adapters live.

-- The signature is replaced in the text as stored, without parsing it. A stored message is valid
-- JSON to the parser that wrote it and still not always castable to jsonb: PostgreSQL refuses a
-- \u0000 escape, and a table of whatever was posted to a callback endpoint holds some. A scrub
-- that failed on one such row would fail the migration and leave every signature where it was.
update bank_callback
   set payload = regexp_replace(payload,
                                '"signature"\s*:\s*"(?:[^"\\]|\\.)*"',
                                '"signature":"<redacted>"',
                                'g')
 where provider = 'demo'
   and payload ~ '"signature"\s*:\s*"';

-- The indexed columns do need the message parsed. A row that cannot be cast keeps its nulls; the
-- count is reported, and such a row was never a message the adapter could have acted on.
do $$
declare
    r record;
    skipped integer := 0;
begin
    for r in select id, payload from bank_callback
              where provider = 'demo' and va_number is null and bank_reference is null
    loop
        begin
            update bank_callback
               set va_number      = left(r.payload::jsonb ->> 'accountNumber', 64),
                   bank_reference = left(r.payload::jsonb ->> 'transactionId', 64)
             where id = r.id;
        exception when others then
            skipped := skipped + 1;
        end;
    end loop;
    raise notice 'bank_callback: % demo row(s) could not be parsed and keep null va_number and bank_reference', skipped;
end
$$;
