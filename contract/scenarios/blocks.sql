delete from blocks where user_id=1;
insert into blocks (user_id, trainer_id, created_at, updated_at) select 1, id, date_sub(now(), interval id day), now() from trainers order by id limit 3;
