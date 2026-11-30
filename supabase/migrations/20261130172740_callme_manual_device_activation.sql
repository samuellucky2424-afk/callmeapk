-- Apply to the CALL ME Supabase project that already has users, crypto_payments,
-- payment_methods and admin_users. This migration does not modify legacy payments.
alter table public.crypto_payments
  add column if not exists activation_device text,
  add column if not exists activation_claim_hash text,
  add column if not exists activation_tx_hash text,
  add column if not exists activation_network text,
  add column if not exists activation_destination text,
  add column if not exists activation_approved_at timestamptz;

create unique index if not exists crypto_payments_activation_device_uidx
  on public.crypto_payments (activation_device) where activation_device is not null;
create unique index if not exists crypto_payments_activation_tx_uidx
  on public.crypto_payments (activation_tx_hash) where activation_tx_hash is not null;

create or replace function public.guard_callme_activation_payment()
returns trigger language plpgsql security invoker set search_path = '' as $$
begin
  if current_user not in ('service_role', 'postgres', 'supabase_admin') then
    if tg_op in ('UPDATE', 'DELETE') and old.activation_device is not null then
      raise exception 'Activation payments are server-managed' using errcode = '42501';
    end if;
    if tg_op in ('INSERT', 'UPDATE') and
       (new.activation_device is not null or new.activation_claim_hash is not null or
        new.activation_tx_hash is not null or new.activation_network is not null or
        new.activation_destination is not null or new.activation_approved_at is not null) then
      raise exception 'Activation payments are server-managed' using errcode = '42501';
    end if;
  end if;
  if tg_op = 'DELETE' then return old; end if;
  if new.activation_device is not null and new.status = 'confirmed' and new.activation_approved_at is null then
    raise exception 'Use the CALL ME activation approval operation' using errcode = '42501';
  end if;
  return new;
end;
$$;

drop trigger if exists guard_callme_activation_payment on public.crypto_payments;
create trigger guard_callme_activation_payment before insert or update or delete
  on public.crypto_payments for each row execute function public.guard_callme_activation_payment();

create or replace function public.submit_callme_activation_payment(
  p_user uuid, p_email text, p_device text, p_claim_hash text, p_tx_hash text, p_method uuid
) returns uuid language plpgsql security invoker set search_path = '' as $$
declare
  v_method public.payment_methods%rowtype;
  v_payment public.crypto_payments%rowtype;
begin
  -- Serialize only submissions for the same device. The transaction ID index
  -- independently prevents using the same transfer for a second device.
  perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(p_device, 0));
  select * into v_payment from public.crypto_payments where activation_device = p_device;
  if found then
    if v_payment.activation_claim_hash = p_claim_hash and v_payment.activation_tx_hash = p_tx_hash then
      return v_payment.id;
    end if;
    raise exception 'An activation request already exists for this device' using errcode = '23505';
  end if;

  select * into v_method from public.payment_methods
  where id = p_method and is_active and btrim(crypto_currency) <> '' and btrim(wallet_address) <> '';
  if not found then
    raise exception 'Payment method is unavailable' using errcode = '22023';
  end if;

  insert into public.users (id, email) values (p_user, p_email)
  on conflict (id) do nothing;
  insert into public.crypto_payments (
    user_id, amount, currency, credits, crypto_currency, status,
    activation_device, activation_claim_hash, activation_tx_hash, activation_network, activation_destination
  ) values (
    p_user, 30, 'USD', 0, upper(v_method.crypto_currency), 'pending',
    p_device, p_claim_hash, p_tx_hash, v_method.network, v_method.wallet_address
  ) returning * into v_payment;
  return v_payment.id;
end;
$$;

create or replace function public.approve_callme_activation_payment(p_payment uuid, p_admin uuid)
returns uuid language plpgsql security invoker set search_path = '' as $$
declare
  v_payment public.crypto_payments%rowtype;
begin
  if not exists (select 1 from public.admin_users where user_id = p_admin) then
    raise exception 'Administrator access required' using errcode = '42501';
  end if;
  select * into v_payment from public.crypto_payments
    where id = p_payment and activation_device is not null for update;
  if not found then
    raise exception 'Activation payment not found' using errcode = 'P0002';
  end if;
  if v_payment.activation_approved_at is not null then return v_payment.id; end if;
  if v_payment.status <> 'pending' then
    raise exception 'Activation payment is no longer pending' using errcode = '22023';
  end if;

  update public.users set is_premium = true, updated_at = now() where id = v_payment.user_id;
  update public.crypto_payments
    set status = 'confirmed', confirmed_by = p_admin, confirmed_at = now(), activation_approved_at = now()
    where id = p_payment;
  return v_payment.id;
end;
$$;

revoke all on function public.guard_callme_activation_payment() from public, anon, authenticated;
revoke all on function public.submit_callme_activation_payment(uuid, text, text, text, text, uuid) from public, anon, authenticated;
revoke all on function public.approve_callme_activation_payment(uuid, uuid) from public, anon, authenticated;
grant execute on function public.submit_callme_activation_payment(uuid, text, text, text, text, uuid) to service_role;
grant execute on function public.approve_callme_activation_payment(uuid, uuid) to service_role;
