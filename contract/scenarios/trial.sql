-- 회원 1(명부 행 1)의 무료 체험 이용권을 일반으로 바꿔 체험 상품이 보이게 한다
update pt_tickets set type='NORMAL' where id=98;
