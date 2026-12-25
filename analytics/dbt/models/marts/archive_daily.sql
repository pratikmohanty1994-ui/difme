-- How long a payment event takes from its moment to the lakehouse (ADR-017): until the archive job wrote it; it can be queried
-- after the job's next checkpoint, at most 2 s later. A replay or an outage shows as a long time, as it should.
select
    event_day                                                                                   as day,
    count(*)                                                                                    as events,
    approx_percentile(date_diff('millisecond', event_timestamp, archived_at), 0.5)              as p50_ms,
    approx_percentile(date_diff('millisecond', event_timestamp, archived_at), 0.99)             as p99_ms
from {{ ref('stg_payment_events') }}
where archived_at is not null and event_timestamp is not null   -- events archived before 2026-12-25 have no archive time
group by 1
