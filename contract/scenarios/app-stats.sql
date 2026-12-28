insert into center_app_usages (center_id, center_user_id, platform, used_on, created_at, updated_at)
select 1, id, 'IOS', curdate(), now(), now() from center_users where center_id = 1 and user_id is not null limit 7;
insert into center_app_usages (center_id, center_user_id, platform, used_on, created_at, updated_at)
select 1, id, 'WEB', curdate(), now(), now() from center_users where center_id = 1 and user_id is not null limit 3;
insert into app_install_clicks (center_id, device_os, created_at, updated_at) values (1, 'IOS', now(), now()), (1, 'ANDROID', now() - interval 10 day, now());
