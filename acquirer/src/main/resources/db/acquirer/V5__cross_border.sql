-- Phase 6: multi-currency merchant onboarding, FX conversion tracking on authorisations and disputes, per-currency payouts.

alter table merchants
    add column currency char(3) not null default 'USD';

alter table authorisations
    add column billing_amount_cents bigint,
    add column billing_currency     char(3),
    add column conversion_rate      char(8);

update authorisations
set billing_amount_cents = amount_cents,
    billing_currency     = currency
where billing_amount_cents is null;

alter table disputes
    add column currency             char(3) not null default '840',
    add column billing_amount_cents bigint,
    add column billing_currency     char(3),
    add column conversion_rate      char(8);

update disputes
set billing_amount_cents = amount_cents,
    billing_currency     = '840'
where billing_amount_cents is null;

alter table payouts
    add column currency char(3) not null default 'USD';
