-- Phase 6: cross-border FX conversion, dual-currency clearing records, and per-currency settlements.

alter table authorisations
    add column billing_amount_cents bigint,
    add column billing_currency     char(3),
    add column conversion_rate      char(8);

update authorisations
set billing_amount_cents = amount_cents,
    billing_currency     = currency
where billing_amount_cents is null;

alter table clearing_records
    add column currency                   char(3) not null default '840',
    add column billing_amount_cents       bigint,
    add column billing_currency           char(3) not null default '840',
    add column conversion_rate            char(8),
    add column interchange_billing_cents  bigint not null default 0,
    add column billing_settlement_id      text;

update clearing_records
set billing_amount_cents      = amount_cents,
    interchange_billing_cents = interchange_cents
where billing_amount_cents is null;

create index clearing_records_unsettled_billing
    on clearing_records (id) where status = 'ROUTED' and billing_settlement_id is null;

alter table settlements
    add column seq      bigserial,
    add column currency char(3) not null default '840';

alter table settlement_positions
    add column currency char(3) not null default '840';
