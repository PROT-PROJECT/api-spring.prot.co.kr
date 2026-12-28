-- 트레이너 1 / 센터 1: 격주 반복 가능시간 두 개 (시작 주가 다르다)
delete from availabilities where id between 9201 and 9205;
insert into availabilities (id, trainer_id, center_id, day, repeat_type, started_on, ended_on, start_time, end_time, slot_minutes, created_at, updated_at) values
 (9201,1,1,'THU','BIWEEKLY','2026-12-03','2027-03-01','09:00','12:00',30,now(),now()),
 (9202,1,1,'MON','BIWEEKLY','2026-12-14','2027-03-01','10:00','11:00',60,now(),now());
