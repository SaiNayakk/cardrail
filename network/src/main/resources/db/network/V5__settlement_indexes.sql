-- A settlement's records are read by settlement, to count them and for each member's report: without these, every
-- cut-off reads all clearing history.
create index clearing_records_settlement on clearing_records (settlement_id) where settlement_id is not null;
create index clearing_records_billing_settlement on clearing_records (billing_settlement_id)
    where billing_settlement_id is not null;
