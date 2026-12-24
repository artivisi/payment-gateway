-- The callback recorder redacted one property name and read the indexed columns from two others,
-- all three belonging to a single bank. Every other adapter's messages were stored with the
-- signature as sent and with va_number and bank_reference null. Adapters now declare these names
-- (CallbackShape); this repairs the rows already stored for the one adapter this repository ships
-- that signs in the body. Rows of adapters built elsewhere are repaired where those adapters live.

update bank_callback
   set payload = (payload::jsonb || jsonb_build_object('signature', '<redacted>'))::text
 where provider = 'demo'
   and jsonb_exists(payload::jsonb, 'signature');

update bank_callback
   set va_number      = left(payload::jsonb ->> 'accountNumber', 64),
       bank_reference = left(payload::jsonb ->> 'transactionId', 64)
 where provider = 'demo'
   and va_number is null
   and bank_reference is null;
