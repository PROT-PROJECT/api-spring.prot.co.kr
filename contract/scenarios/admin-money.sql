insert into subscription_payments (center_subscription_id, order_id, is_scheduled, period_started_on, period_ended_on, supply_amount, tax_amount, amount, status, card_company, card_number, card_approval_number, failure_code, failure_message, paid_at, refund_amount, refund_reason, refunded_at, created_at, updated_at) values
(1, 'ord-a1', 1, '2026-11-01', '2026-11-30', 100000, 10000, 110000, 'PAID', '신한', '1234-****', 'ap1', NULL, NULL, '2026-11-01 10:00:00', NULL, NULL, NULL, '2026-11-01 09:59:00', now()),
(1, 'ord-a2', 1, '2026-10-01', '2026-10-31', 100000, 10000, 110000, 'REFUNDED', '신한', '1234-****', 'ap2', NULL, NULL, '2026-10-01 10:00:00', 110000, '요청', '2026-10-05 10:00:00', '2026-10-01 09:59:00', now()),
(2, 'ord-b1', 0, '2026-12-01', '2026-12-31', 50000, 5000, 55000, 'FAILED', NULL, NULL, NULL, 'REJECT', '한도 초과', NULL, NULL, NULL, NULL, '2026-12-01 09:00:00', now()),
(2, 'ord-b2', 0, '2026-12-01', '2026-12-31', 50000, 5000, 55000, 'CONFIRMING', NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, '2026-12-02 09:00:00', now());
insert into admin_access_logs (admin_id, target_type, target_id, reason, created_at, updated_at) values
(1, 'INQUIRY', 1, '민원 확인', '2026-12-10 10:00:00', now()), (1, 'CONVERSATION', 1, '신고 확인', '2026-12-11 10:00:00', now());
insert into admins (id, email, name, role, password, created_at, updated_at, deleted_at) values
(901, 'general@example.com', '일반', 'GENERAL', 'x', now(), now(), NULL), (902, 'settle@example.com', '정산', 'SETTLEMENT', 'x', now(), now(), NULL), (903, 'gone@example.com', '탈퇴', 'GENERAL', 'x', now(), now(), now());
