-- What has settled but isn't paid out yet: every clearing round asks this for each merchant, and it is always a small
-- part of the payments.
create index authorisations_to_pay_out on authorisations (merchant_id)
    where settlement_id is not null and payout_id is null;
