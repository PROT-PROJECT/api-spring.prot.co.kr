-- 회원 1 의 지금 센터 1 이 이용요금 결제가 끝남 (이용 종료)
update center_subscriptions set status='ENDED', is_exempt=0 where center_id=1;
