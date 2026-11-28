-- Phase 6: closed-loop cross-border FX (INR merchants paid in INR; Meridian cardmembers billed in USD).

alter table merchants
    add column currency char(3) not null default 'USD';

alter table authorisations
    add column tx_amount_cents bigint,
    add column tx_currency     char(3) not null default '840',
    add column conversion_rate char(8);

update authorisations
set tx_amount_cents = amount_cents
where tx_amount_cents is null;

alter table payouts
    add column currency char(3) not null default 'USD';
