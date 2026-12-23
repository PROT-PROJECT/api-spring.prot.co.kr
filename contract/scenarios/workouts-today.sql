insert into workouts (center_id, center_user_id, routine_id, started_at, ended_at, paused_seconds, types, created_at, updated_at) values
(1, 1, NULL, concat(curdate(), ' 09:00:00'), concat(curdate(), ' 09:50:00'), 0, NULL, now(), now()),
(1, 1, 1, concat(curdate(), ' 07:00:00'), concat(curdate(), ' 07:40:00'), 0, '["LOWER"]', now(), now()),
(1, 1, NULL, concat(curdate(), ' 07:00:00'), concat(curdate(), ' 07:20:00'), 0, NULL, now(), now()),
(1, 1, NULL, date_sub(concat(curdate(), ' 10:00:00'), interval 1 day), date_sub(concat(curdate(), ' 11:00:00'), interval 1 day), 0, NULL, now(), now()),
(1, 2, NULL, concat(curdate(), ' 08:00:00'), concat(curdate(), ' 08:30:00'), 0, NULL, now(), now()),
(1, 1, NULL, concat(curdate(), ' 11:00:00'), NULL, 0, NULL, now(), now());
