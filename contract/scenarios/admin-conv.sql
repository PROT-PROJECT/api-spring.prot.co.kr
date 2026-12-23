insert into conversation_reports (conversation_id, user_id, trainer_id, reason, handled_at, created_at, updated_at) values
(1, 1, NULL, '욕설', NULL, now(), now()), (1, NULL, 1, '스팸', NULL, now(), now()), (2, 2, NULL, '기타', '2026-12-20 10:00:00', now(), now());
update conversations set assigned_admin_id = 1 where id = 1;
