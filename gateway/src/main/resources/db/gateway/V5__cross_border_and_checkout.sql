-- Phase 6: merchant currency, cross-border billing details on payments, and hosted checkout sessions.

alter table merchants
    add column currency char(3) not null default 'USD';

alter table payments
    add column billing_amount_cents bigint,
    add column billing_currency     char(3),
    add column conversion_rate      char(8),
    add column checkout_session_id  text;

alter table disputes
    add column currency char(3) not null default 'USD';

alter table payouts
    add column currency char(3) not null default 'USD';

create table checkout_sessions (
    id                   text primary key,
    merchant_id          text not null references merchants (id),
    amount_cents         bigint not null check (amount_cents > 0),
    currency             char(3) not null,
    billing_amount_cents bigint,
    billing_currency     char(3),
    conversion_rate      char(8),
    description          text,
    client_reference_id  text,
    return_url           text not null,
    cancel_url           text,
    payment_id           text references payments (id),
    status               text not null check (status in ('OPEN', 'COMPLETE', 'EXPIRED')),
    created_at           timestamptz not null default now(),
    expires_at           timestamptz not null
);

create index checkout_sessions_merchant on checkout_sessions (merchant_id, created_at desc);
