delete from user_coupons where id between 9101 and 9110; delete from coupon_pt_products where coupon_id between 9101 and 9110; delete from coupons where id between 9101 and 9110;
delete from point_histories where user_id=1 and center_id=1; delete from pt_products where id=9101;
update centers set is_point_enabled=0 where id=1;
