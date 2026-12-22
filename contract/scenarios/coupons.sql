-- 회원 1 / 센터 1: 포인트 켬, 잔액 150. 교환할 수 있는 쿠폰(전체, 한 달 한도, 특정 상품, 상품 없는 특정 상품, 숨김)과 내 쿠폰(사용 가능, 사용, 만료, 회수)
delete from user_coupons where id between 9101 and 9110; delete from coupon_pt_products where coupon_id between 9101 and 9110; delete from coupons where id between 9101 and 9110;
delete from point_histories where user_id=1 and center_id=1; delete from pt_products where id=9101;
update centers set is_point_enabled=1 where id=1;
insert into point_histories (user_id,center_id,reason,point,remaining_point,expires_on,created_at,updated_at) values (1,1,'CHECK_IN',150,150,date_add(curdate(), interval 100 day),now(),now());
insert into pt_products (id,center_id,trainer_id,name,type,price,lesson_count,lesson_minutes,valid_months,is_visible,`order`,created_at,updated_at) select 9101,1,min(id),'PT 10회','COUNT',500000,10,50,3,1,1,now(),now() from trainers;
insert into coupons (id,center_id,name,target,required_point,discount_amount,min_payment_amount,valid_days,monthly_limit,is_visible,created_at,updated_at) values
 (9101,1,'전체 쿠폰','ALL',100,1000,0,30,NULL,1,now(),now()),
 (9102,1,'한도 쿠폰','PT',50,2000,10000,30,1,1,now(),now()),
 (9103,1,'상품 쿠폰','PRODUCT',200,5000,0,60,NULL,1,now(),now()),
 (9104,1,'빈 상품 쿠폰','PRODUCT',10,500,0,60,NULL,1,now(),now()),
 (9105,1,'숨김 쿠폰','ALL',10,500,0,60,NULL,0,now(),now());
insert into coupon_pt_products (coupon_id, pt_product_id) values (9103, 9101);
insert into user_coupons (id,coupon_id,exchange_key,center_id,user_id,name,target,required_point,discount_amount,min_payment_amount,pt_products,issued_at,valid_until,used_at,revoked_at,revoke_reason,created_at,updated_at) values
 (9101,9102,'k1',1,1,'한도 쿠폰','PT',50,2000,10000,NULL,now(),date_add(curdate(), interval 20 day),NULL,NULL,NULL,now(),now()),
 (9102,9101,'k2',1,1,'전체 쿠폰','ALL',100,1000,0,NULL,date_sub(now(), interval 3 day),date_add(curdate(), interval 5 day),date_sub(now(), interval 1 day),NULL,NULL,now(),now()),
 (9103,9103,'k3',1,1,'상품 쿠폰','PRODUCT',200,5000,0,'[{"id":9101,"name":"PT 10회"}]',date_sub(now(), interval 40 day),date_sub(curdate(), interval 2 day),NULL,NULL,NULL,now(),now()),
 (9104,9101,'k4',1,1,'전체 쿠폰','ALL',100,1000,0,NULL,date_sub(now(), interval 9 day),date_add(curdate(), interval 9 day),NULL,date_sub(now(), interval 2 day),'회수 사유',now(),now());
