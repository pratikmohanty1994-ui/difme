-- Account openings the fraud screen alerted on and an officer then decided (ADR-035): the only fraud alerts a person labels.
-- An alert nobody looked at in time ("expired") says nothing about the alert. Archived at least once, so an opening counts once.
select
    subject_id                                              as application_id,
    cast(date_trunc('day', min(event_timestamp)) as date)   as review_day,
    max(json_extract_scalar(payload, '$.outcome')) = 'completed' as cleared
from {{ source('events', 'audit_events') }}
where topic = 'kyc.stepup.v1'
  and json_extract_scalar(payload, '$.step') = 'fraud_screen'
  and json_extract_scalar(payload, '$.fraud_screen') = 'ALERT'
  and json_extract_scalar(payload, '$.outcome') in ('completed', 'failed')
group by subject_id
