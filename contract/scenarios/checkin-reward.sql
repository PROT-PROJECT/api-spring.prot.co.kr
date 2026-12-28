-- 오늘 체크인 보상(경험치, 포인트, 2주 보너스) 과 오늘 시작해 끝낸 운동
insert into xp_histories (user_id, reason, xp, earned_on, created_at, updated_at) values (1,'CHECK_IN',10,curdate(),now(),now()),(1,'STREAK_TWO_WEEKS',20,curdate(),now(),now());
update centers set is_point_enabled = 1 where id = 1;
insert into point_histories (user_id, center_id, reason, point, remaining_point, expires_on, created_at, updated_at) values (1,1,'CHECK_IN',100,100,date_add(curdate(), interval 1 year),now(),now()),(1,1,'STREAK_TWO_WEEKS',200,200,date_add(curdate(), interval 1 year),now(),now());
