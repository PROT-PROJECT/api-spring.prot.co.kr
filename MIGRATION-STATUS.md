# PHP → Spring 전환 상태 (2026-12-29)

PHP 라우트 469개((메서드, 경로) 쌍, HEAD 제외) 중 452개는 Spring 이 처리하고, PHP 와 응답·DB 변화를 비교해 같음을 확인했다. 나머지 17개(실시간 채팅 13, 토스 4)는 Spring 핸들러가 없어 PHP 가 전부 처리한다. Spring 이 처리하는 452개 가운데 19개(토스 15, PT 건강정보 4)는 Spring 이 먼저 받고 토스나 암호화 키가 필요할 때만 501 로 PHP 에 넘긴다. PHP 에 없는 Spring 전용 경로도 14개 있다(소셜 로그인, 연락처 연결, 접근 요청, 센터 지표). 정기 작업은 PHP Kernel 23개 가운데 19개를 Spring 이 옮겨 가졌고(꺼짐), 4개(토스)는 PHP 에 남는다. 출시는 nginx 가 경로별로 Spring 과 PHP 로 나눠 보내는 형태이고(`deploy/nginx`, 롤백은 `deploy/README.md`), 그룹별 수는 `python3 deploy/nginx/groups.py` 로 센다. 남은 것은 출시 뒤 하나씩 옮긴다.

## PHP 에 남는 것 (이유)

| 묶음 | 라우트 | 이유 |
|---|---|---|
| 토스 결제 (PHP 가 전부) | owner/subscription(card, pay), owner/center/toss-key(저장, 삭제) | 토스 승인, 빌링키, 암호화 키 저장이 필요 (Spring 에 토스 클라이언트 없음) |
| 토스 결제 (Spring 이 일부, 501 이면 PHP) | owner/payments(refund, receipt), owner/subscription(조회, cancel), pt-bookings(orders, orders/confirm, cancel), trainer pt-bookings reject, admin subscription-payments refund, admin centers(삭제, 수정, subscription/cancel), admin owners 삭제(빌링 키가 있을 때) | 돈이 움직이는 호출만 PHP 가 한다 |
| 실시간 채팅 | conversations(생성, messages, read, reports) 3종 계정 10개, broadcasting/auth 3종 | Reverb 웹소켓이 PHP 쪽. 발행기(`notification/Reverb.java`)는 있으나 실제 서버로 시험 못 함 |
| PT 건강정보 (키가 없을 때만) | health-consents, 트레이너 건강 기록 조회·저장, 건강정보 동의 | `APP_KEY` 가 없으면 Spring 이 501 로 PHP 에 넘긴다 (키가 있으면 Spring 이 처리) |
| 정기 작업 4개 | subscriptions:charge, confirm-payments, end-canceled, payments:close-unconfirmed-orders | 토스. PHP 크론이 계속 돈다 (`deploy/CUTOVER.md` 6장) |

예전에 PHP 에 남겨 두었던 사진(images, 프로필, 센터, 공지, 문의), 관리자 비밀번호 찾기, 대표 회원 쓰기, 대표 센터 가입, 원문 열람, 링크 미리보기는 지금 Spring 이 처리한다.

## 출시 전에 정해야 할 것

1. 요청 횟수·실패 횟수 제한(관리자/대표 로그인 5회/5분, 인증번호 발송, 경로별 분당 제한)은 Spring 메모리에 둔다(2026-12-28 결정, Redis 는 붙이지 않는다). 재시작하면 비고 PHP 와 합쳐지지 않는다.
2. Spring 운영 환경 변수를 PHP 와 같게 받아야 한다: `PROT_ENVIRONMENT=prod`(아니면 인증번호 문자를 보내지 않는다), `JWT_SECRET`, `NCP_*`, `REVIEW_*`, `MAIL_*`, `APP_NAME`, `AWS_BUCKET`, `PROT_MEDIA_BASE_URL`, `NTS_SERVICE_KEY`, `TOSS_BILLING_SECRET_KEY`, `FIREBASE_CREDENTIALS`, `REVERB_*`, `APP_CLIENT_URL`, 스케줄러(`prot.scheduler.enabled`). 필수 26개는 `deploy/preflight.sh` 가 점검한다. 값은 문서에 적지 않는다.
3. 운영 데이터 복사본으로 읽기·쓰기 비교, 롤백 연습, 실제 FCM 발송 확인.
4. `scheduler` 는 PHP 의 `schedule:run` 과 동시에 켜면 알림이 두 번 나간다. 한쪽만 켠다.

## 비교 도구

- 읽기: `contract/compare.py`, 쓰기: `contract/write_compare.py`(느림) / `write_compare_fast.py`, 정기 실행: `contract/scheduler_compare.py`
- 쓰기 케이스: `contract/write-cases*.json` (세션별 파일)
- nginx 지도 검사: `python3 deploy/nginx/check.py routes.json --strict-cases`

## 결정 대기 (사용자 확인 필요, 기본값으로 두고 진행 중)

| 항목 | 기본값 | 필요한 것 |
|---|---|---|
| Spring 저장소와 PR | 끝남 | 저장소가 있고 PR 로 병합한다 (CI: `.github/workflows/ci.yml`) |
| 운영 트래픽을 Spring 으로 돌릴지 | 돌리지 않음 (PHP 출시) | 운영 데이터 복사본 비교, 롤백 연습 뒤 결정 |
| 로그인 실패·인증번호 횟수 제한 저장소 | Spring 메모리 (PHP 와 공유 안 됨) | **결정됨** (2026-12-28, Redis 는 붙이지 않는다) |
| 운영 서버 환경 변수 | 로컬 값 없음 | 서버에서 `sh deploy/preflight.sh` 로 필수 26개 점검 (선택 항목은 따로 표시) |
| nginx | `recursive_error_pages on;` 필요 | `deploy/nginx/site-example.conf` 참고 |
| 정기 작업(scheduler) | 꺼짐 | PHP 와 동시에 켜면 알림이 두 번 나감. 한쪽만 |
| 실제 FCM·Reverb 확인 | 못 함 | 운영과 같은 키로 실제 발송 확인 |
| PHP 저장소 작은 변경 | 없음 | 토스 기본 URL 을 설정에서 읽는 변경(`TOSS_BASE_URL`, `config/services.php`)은 PHP `dev` 에 있고 `main` 에는 아직 없다. PHP `dev` → `main` 때 같이 올라간다 (deploy/POST-RELEASE.md) |
