-- Backs the Analytics remote (PDF §5.9) through Trino's Iceberg catalog (qry-svc /v1/analytics/fraud-daily).
-- False positives are known for account openings only: an officer decides each opening the fraud screen alerts on. An alert on
-- a payment stops the payment and nobody labels it, so no false-positive number is given for payments.
with payments as (
    select event_day as day, count(*) as initiated
    from {{ ref('stg_payment_events') }}
    where event_name = 'PaymentInitiated'
    group by 1
),
alerts as (
    select alert_day as day,
           count(*)                         as alerts,
           count_if(action = 'HARD_BLOCK')  as hard_blocks
    from {{ ref('stg_fraud_alerts') }}
    group by 1
),
reviews as (
    select review_day as day,
           count(*)          as openings_reviewed,
           count_if(cleared) as openings_cleared
    from {{ ref('stg_opening_reviews') }}
    group by 1
),
days as (
    select day from payments union select day from alerts union select day from reviews
)
select
    d.day,
    coalesce(p.initiated, 0)            as payments,
    coalesce(a.alerts, 0)               as alerts,
    coalesce(a.hard_blocks, 0)          as hard_blocks,
    coalesce(r.openings_reviewed, 0)    as openings_reviewed,
    coalesce(r.openings_cleared, 0)     as openings_cleared,   -- the false positives among them
    cast(null as double)                as cost_per_txn_usd    -- not in the lakehouse; null, not a cost of zero
from days d
left join payments p on p.day = d.day
left join alerts a on a.day = d.day
left join reviews r on r.day = d.day
where d.day is not null
