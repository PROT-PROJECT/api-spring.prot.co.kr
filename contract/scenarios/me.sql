-- 회원 1: 동의 시각, 닉네임. 회원 2: 센터 없음. 회원 3: 센터 2 의 이용이 끝남
update users set nickname='닉', marketing_agreed_at='2026-12-01 10:00:00', location_agreed_at='2026-12-02 11:30:15' where id=1;
