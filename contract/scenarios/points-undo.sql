delete from point_histories where user_id=1 and center_id=1;
delete from user_coupons where id=9001;
delete from coupons where id=9001;
update centers set is_point_enabled=0 where id=1;
