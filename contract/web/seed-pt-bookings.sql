insert into pt_bookings (id,center_id,center_user_id,trainer_id,pt_product_id,pt_ticket_id,product_name,lesson_minutes,scheduled_started_at,scheduled_ended_at,cancel_policy,status,created_at,updated_at)
values (9001,1,1,1,NULL,4,'B시험 PT 취소용',60,concat(date(date_add(now(),interval 3 day)),' 10:00:00'),concat(date(date_add(now(),interval 3 day)),' 11:00:00'),'PREVIOUS_DAY','PENDING',now(),now()),
(9002,1,1,1,NULL,4,'B시험 PT 반려용',60,concat(date(date_add(now(),interval 4 day)),' 10:00:00'),concat(date(date_add(now(),interval 4 day)),' 11:00:00'),'PREVIOUS_DAY','PENDING',now(),now());
