-- 회원 1: 오늘 체크인 경험치(10), 칭호 경계(경험치 990 -> 1000 을 막 넘김), 대표 칭호 선택
insert into xp_histories (user_id, reason, xp, earned_on, created_at, updated_at) values (1,'CHECK_IN',10,curdate(),now(),now()),(1,'STREAK_TWO_WEEKS',20,curdate(),now(),now());
update users set xp = 1010, representative_title = 'HELLINI' where id = 1;
