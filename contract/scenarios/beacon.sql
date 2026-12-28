-- 비콘 필드 비교용: 회원 1 은 센터 1 이 저장된 센터이고 센터 1,2,3 의 명부에 있다 (시더)
update centers set beacon_uuid='11111111-1111-4111-8111-111111111111', beacon_major=7 where id=1;
update centers set beacon_uuid='22222222-2222-4222-8222-222222222222', beacon_major=8 where id=2;
update centers set beacon_uuid='33333333-3333-4333-8333-333333333333', beacon_major=9 where id=3;
