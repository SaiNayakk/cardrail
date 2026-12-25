-- A payment's reference as varchar, not char: the driver sends strings as varchar, and Postgres can't use a char
-- column's index for those, so every lookup by reference read all payments. The values are the same 12 digits.
alter table reversals drop constraint reversals_rrn_fkey;
alter table disputes drop constraint disputes_rrn_fkey;

alter table authorisations
    alter column rrn type varchar(12),
    alter column original_rrn type varchar(12);
alter table reversals alter column rrn type varchar(12);
alter table disputes alter column rrn type varchar(12);

alter table reversals add constraint reversals_rrn_fkey foreign key (rrn) references authorisations (rrn);
alter table disputes add constraint disputes_rrn_fkey foreign key (rrn) references authorisations (rrn);
