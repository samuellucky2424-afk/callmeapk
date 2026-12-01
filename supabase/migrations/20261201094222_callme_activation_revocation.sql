-- Preserve confirmed payment history while revoking the associated device key.
alter table public.crypto_payments
  add column if not exists activation_revoked_at timestamptz,
  add column if not exists activation_revoked_by uuid;

do $$
begin
  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.crypto_payments'::regclass
      and conname = 'callme_activation_revocation_fields_check'
  ) then
    alter table public.crypto_payments
      add constraint callme_activation_revocation_fields_check check (
        (activation_revoked_at is null and activation_revoked_by is null)
        or (activation_device is not null and activation_approved_at is not null
            and activation_revoked_at is not null and activation_revoked_by is not null)
      );
  end if;
end;
$$;
