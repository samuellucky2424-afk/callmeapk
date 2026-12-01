-- Device requests can arrive without a transaction ID. An admin records it at approval.
do $$
begin
  if not exists (
    select 1 from pg_constraint
    where conrelid = 'public.crypto_payments'::regclass
      and conname = 'callme_approved_activation_requires_tx'
  ) then
    alter table public.crypto_payments add constraint callme_approved_activation_requires_tx
      check (activation_approved_at is null or
        (activation_tx_hash is not null and activation_tx_hash ~ '^[0-9a-f]{64}$'));
  end if;
end;
$$;

create or replace function public.approve_callme_bitcoin_receipt(p_payment uuid, p_admin uuid, p_tx_hash text)
returns uuid language plpgsql security invoker set search_path = '' as $$
declare
  v_payment public.crypto_payments%rowtype;
  v_hash text;
begin
  if not exists (select 1 from public.admin_users where user_id = p_admin) then
    raise exception 'Administrator access required' using errcode = '42501';
  end if;
  select * into v_payment from public.crypto_payments
    where id = p_payment and activation_device is not null for update;
  if not found then
    raise exception 'Activation payment not found' using errcode = 'P0002';
  end if;
  if p_tx_hash is not null and v_payment.activation_tx_hash is not null
      and p_tx_hash <> v_payment.activation_tx_hash then
    raise exception 'This request already has a different transaction ID' using errcode = 'P0001';
  end if;
  v_hash := coalesce(v_payment.activation_tx_hash, p_tx_hash);
  if v_hash is null or v_hash !~ '^[0-9a-f]{64}$' then
    raise exception 'Enter the verified Bitcoin transaction ID' using errcode = '22004';
  end if;
  if v_payment.activation_tx_hash is null then
    update public.crypto_payments set activation_tx_hash = v_hash where id = p_payment;
  end if;
  return public.approve_callme_activation_payment(p_payment, p_admin);
end;
$$;

revoke all on function public.approve_callme_bitcoin_receipt(uuid,uuid,text) from public, anon, authenticated;
grant execute on function public.approve_callme_bitcoin_receipt(uuid,uuid,text) to service_role;
