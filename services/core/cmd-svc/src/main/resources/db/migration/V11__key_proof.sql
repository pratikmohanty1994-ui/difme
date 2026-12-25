-- Where the phone's key is, as its chip proved (ADR-016): STRONGBOX, TEE, or null when it showed no proof.
ALTER TABLE core.payment_device ADD COLUMN key_held varchar(16);
ALTER TABLE core.phone_link ADD COLUMN key_held varchar(16);
