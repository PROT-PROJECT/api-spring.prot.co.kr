delete from media where model_type='center' and model_id=6;
delete from membership_products where center_id=6 and name in ('3개월','1개월','숨김');
delete from center_facilities where center_id=6 and name in ('샤워실','주차');
update center_subscriptions set status='PENDING', is_exempt=1, period_ended_on=NULL where center_id in (3,4,5);
update centers set deleted_at=NULL where id=2;
delete from holidays where name='임시공휴일';
