-- DIFME: the evaluation store finds a pain.001's evaluation by its message id. Upstream derives messageid only from
-- pacs.002 (FIToFIPmtSts.GrpHdr.MsgId) or a top-level MsgId, so a pain.001 (CstmrCdtTrfInitn.GrpHdr.MsgId) was stored
-- with messageid NULL and GET /v1/admin/reports/getreportbymsgid never found it: every 3-D Secure (ACS) and agent
-- credential (VIC) risk check waited out its budget and failed closed (cluster runs 68-69).
\connect evaluation;
alter table evaluation drop constraint if exists unique_msgid_evaluation;
alter table evaluation drop column if exists messageid;
alter table evaluation add column messageid text generated always as (coalesce(
    evaluation -> 'transaction' -> 'FIToFIPmtSts' -> 'GrpHdr' ->> 'MsgId',
    evaluation -> 'transaction' -> 'CstmrCdtTrfInitn' -> 'GrpHdr' ->> 'MsgId',
    evaluation -> 'transaction' ->> 'MsgId'
)) stored;
alter table evaluation add constraint unique_msgid_evaluation unique (messageId, tenantId);
