-- Phase 6: track original transaction currency/amount and FX conversion rate alongside USD billing.

alter table authorisations
    add column tx_amount_cents bigint,
    add column tx_currency     char(3),
    add column conversion_rate char(8);

update authorisations
set tx_amount_cents = amount_cents,
    tx_currency     = currency
where tx_amount_cents is null;

alter table disputes
    add column tx_amount_cents bigint,
    add column tx_currency     char(3),
    add column conversion_rate char(8);

update disputes
set tx_amount_cents = amount_cents,
    tx_currency     = '840'
where tx_amount_cents is null;
