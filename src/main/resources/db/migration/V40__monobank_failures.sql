-- Requests to the bank that failed in a row: the pause before the next one grows with them
alter table bank_connections
    add column failures integer not null default 0;
