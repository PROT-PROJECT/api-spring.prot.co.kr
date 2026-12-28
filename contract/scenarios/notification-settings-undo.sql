delete from notification_settings where account_type='user' and account_id=1 and type in ('NEWS','MESSAGE');
update users set marketing_agreed_at = NULL where id=1;
