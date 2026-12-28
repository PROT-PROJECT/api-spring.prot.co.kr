-- 센터 API 비교용 임시 데이터 (contract/compare.py 를 돌리기 전에 넣고, centers-undo.sql 로 되돌린다)
insert into media (model_type,model_id,uuid,collection_name,name,file_name,mime_type,disk,conversions_disk,size,manipulations,custom_properties,generated_conversions,responsive_images,order_column,created_at,updated_at) values
('center',6,uuid(),'logo_img','logo','AbC123.png','image/png','public','public',10,'[]','[]','{"optimized":true}','[]',1,now(),now()),
('center',6,uuid(),'photo_imgs','a','p1.jpg','image/jpeg','public','public',10,'[]','[]','{"optimized":true}','[]',2,now(),now()),
('center',6,uuid(),'photo_imgs','b','p2.gif','image/gif','public','public',10,'[]','[]','[]','[]',1,now(),now());
insert into membership_products (center_id,name,months,price,is_visible,`order`,created_at,updated_at) values (6,'3개월',3,300000,1,2,now(),now()),(6,'1개월',1,120000,1,1,now(),now()),(6,'숨김',1,1,0,3,now(),now());
insert into center_facilities (center_id,name,`order`,created_at,updated_at) values (6,'샤워실',2,now(),now()),(6,'주차',1,now(),now());
update center_subscriptions set status='ENDED', is_exempt=0 where center_id=5;
update center_subscriptions set status='CANCEL_RESERVED', is_exempt=0, period_ended_on=curdate() where center_id=4;
update center_subscriptions set status='CANCEL_RESERVED', is_exempt=0, period_ended_on=date_sub(curdate(), interval 1 day) where center_id=3;
update centers set deleted_at=now() where id=2;
insert into holidays (date,name,created_at,updated_at) values (curdate(),'임시공휴일',now(),now());
