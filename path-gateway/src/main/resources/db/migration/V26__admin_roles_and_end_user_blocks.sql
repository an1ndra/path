-- Admin roles/expiry, and blocked end users for per-tenant abuse control.

alter table admin_tokens add column role varchar(16);
alter table admin_tokens add column expires_at timestamp(6) with time zone;

create table blocked_end_users (
    end_user varchar(128) not null,
    reason varchar(255),
    blocked_by varchar(128),
    created_at timestamp(6) with time zone not null,
    primary key (end_user)
);
