delete from xp_histories where user_id = 1 and earned_on = curdate() and reason in ('CHECK_IN','STREAK_TWO_WEEKS') and check_in_id is null;
update users set xp = 980, representative_title = NULL where id = 1;
