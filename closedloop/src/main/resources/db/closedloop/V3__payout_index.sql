-- What was submitted but isn't paid out yet: asked for every payout round.
create index meridian_to_pay_out on authorisations (merchant_id) where status = 'SUBMITTED' and payout_id is null;
