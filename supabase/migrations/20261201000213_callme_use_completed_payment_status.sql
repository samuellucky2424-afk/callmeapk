-- Match the existing crypto_payments status constraint without changing legacy rows.
do $$
declare
  approval_def text := pg_get_functiondef('public.approve_callme_activation_payment(uuid,uuid)'::regprocedure);
  guard_def text := pg_get_functiondef('public.guard_callme_activation_payment()'::regprocedure);
begin
  if strpos(approval_def, 'set status = ''confirmed''') > 0 then
    execute replace(approval_def, 'set status = ''confirmed''', 'set status = ''completed''');
  elsif strpos(approval_def, 'set status = ''completed''') = 0 then
    raise exception 'Unexpected activation approval definition';
  end if;
  if strpos(guard_def, 'new.status = ''confirmed''') > 0 then
    execute replace(guard_def, 'new.status = ''confirmed''', 'new.status in (''completed'', ''confirmed'')');
  elsif strpos(guard_def, 'new.status in (''completed'', ''confirmed'')') = 0 then
    raise exception 'Unexpected activation guard definition';
  end if;
end;
$$;
