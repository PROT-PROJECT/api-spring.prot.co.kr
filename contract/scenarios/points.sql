-- 회원 1 / 센터 1: 쓸 수 있는 적립분, 곧 만료, 이미 만료, 쿠폰 교환(쿠폰 있음/없음), 직원 조정, 소멸. 센터 포인트 켜기
delete from point_histories where user_id=1 and center_id=1;
delete from user_coupons where id in (9001);
delete from coupons where id=9001;
insert into coupons (id,center_id,name,target,required_point,discount_amount,valid_days,created_at,updated_at) values (9001,1,'테스트 쿠폰','PT',100,1000,30,now(),now());
update centers set is_point_enabled=1 where id=1;
insert into user_coupons (id, coupon_id, exchange_key, center_id, user_id, name, target, required_point, discount_amount, min_payment_amount, issued_at, valid_until, created_at, updated_at)
 values (9001,9001,'contract-9001',1,1,'테스트 쿠폰','PT',100,1000,0,now(),date_add(curdate(), interval 10 day),now(),now());
insert into point_histories (user_id,center_id,reason,point,remaining_point,expires_on,memo,user_coupon_id,created_at,updated_at) values
 (1,1,'CHECK_IN',100,100,date_add(curdate(), interval 10 day),null,null,now(),now()),
 (1,1,'STREAK_TWO_WEEKS',200,200,date_add(curdate(), interval 200 day),null,null,now(),now()),
 (1,1,'CHECK_IN',100,0,date_sub(curdate(), interval 1 day),null,null,now(),now()),
 (1,1,'COUPON_EXCHANGE',-100,0,null,null,9001,now(),now()),
 (1,1,'COUPON_EXCHANGE',-50,0,null,null,null,now(),now()),
 (1,1,'ADJUST',500,500,date_add(curdate(), interval 300 day),'이벤트 보정',null,now(),now()),
 (1,1,'EXPIRE',-30,0,null,null,null,now(),now());
