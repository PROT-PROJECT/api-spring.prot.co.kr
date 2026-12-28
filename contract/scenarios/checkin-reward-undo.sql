delete from xp_histories where user_id = 1 and earned_on = curdate() and check_in_id is null and reason in ('CHECK_IN','STREAK_TWO_WEEKS');
delete from point_histories where user_id = 1 and center_id = 1 and point in (100,200) and reason in ('CHECK_IN','STREAK_TWO_WEEKS') and date(created_at) = curdate() and remaining_point = point;
update centers set is_point_enabled = 0 where id = 1;
