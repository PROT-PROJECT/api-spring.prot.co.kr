-- 회원 1: 알림 항목 일부를 끄고 마케팅 수신 동의. 회원 1 이 정지된 상태는 suspended.sql
delete from notification_settings where account_type='user' and account_id=1;
insert into notification_settings (account_type, account_id, type, is_enabled, created_at, updated_at) values ('user',1,'NEWS',0,now(),now()),('user',1,'MESSAGE',0,now(),now());
update users set marketing_agreed_at = now() where id=1;
