-- Money is counted in paise, as whole numbers.
create table account (
    id      varchar(80) primary key,
    name    varchar(80) not null,
    balance bigint      not null default 0,
    is_bank boolean     not null default false, -- where opening money comes from; the only account that may owe
    constraint no_debt check (is_bank or balance >= 0)
);

create table payment (
    id       varchar(80) primary key, -- chosen by the sender, so a repeated payment is recognised
    payer    varchar(80) not null,
    payee    varchar(80) not null,
    paise    bigint      not null check (paise > 0),
    refused  varchar(40),             -- why, or null when the money moved
    made_at  timestamp with time zone not null default current_timestamp
);

-- Every payment that moved money has two entries that add up to zero.
create table entry (
    seq        bigint generated always as identity primary key,
    payment_id varchar(80) not null references payment (id),
    account_id varchar(80) not null references account (id),
    paise      bigint      not null,
    unique (payment_id, account_id)
);
create index entry_account on entry (account_id, seq);
