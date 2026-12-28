update users set suspended_at = '2026-12-20 10:00:00' where id in (2, 27);
update trainers set suspended_at = '2026-12-20 10:00:00' where id in (3);
insert into consent_records (account_type, account_id, document, version, center_id, platform, agreed_at, created_at, updated_at) values
('user', 1, 'TERMS', 'v1', NULL, 'IOS', '2026-12-01 10:00:00', now(), now()),
('user', 1, 'CENTER_THIRD_PARTY', 'v1', 1, 'IOS', '2026-12-02 10:00:00', now(), now()),
('trainer', 1, 'TERMS', 'v1', NULL, 'WEB', '2026-12-03 10:00:00', now(), now());
