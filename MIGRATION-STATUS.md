# PHP → Spring 전환 상태 (2026-12-27)

PHP 라우트 459개(메서드별) 중 PHP 가 전부 처리하는 것은 32개(사진 10, 채팅 13, 비밀번호 재설정 2, 구독 카드·결제 2, 토스 키 2, 그 밖 3)이고 13개는 Spring 이 일부만 처리해 토스가 필요할 때만 PHP 로 넘깁니다. 나머지는 Spring 이 처리하고 PHP 와 응답·DB 변화를 비교해 같음을 확인했다. 나머지 56개는 PHP 에 남긴다. 출시는 nginx 가 경로별로 Spring 과 PHP 로 나눠 보내는 형태이고(`deploy/nginx`, 롤백은 `deploy/README.md`), 남은 것은 출시 뒤 하나씩 옮긴다.

## PHP 에 남는 것 (이유)

| 묶음 | 라우트 | 이유 |
|---|---|---|
| 토스 결제 | owner/payments(POST, refund, receipt), owner/subscription(조회, card, pay, cancel), owner/center/toss-key, pt-bookings(POST, orders, orders/confirm, cancel), trainer pt-bookings reject, admin subscription-payments refund, admin centers(삭제, 수정, subscription/cancel) | 토스 승인·환불·빌링키 호출이 필요 (Spring 에 토스 클라이언트 없음) |
| 실시간 채팅 | conversations(생성, messages, read, reports) 3종 계정, broadcasting/auth 3종 | Reverb 웹소켓이 PHP 쪽. 발행기(`notification/Reverb.java`)는 있으나 실제 서버로 시험 못 함 |
| 사진 | images, trainer/profile, owner/center, owner/notices(POST, PATCH), inquiries, admin trainer-profiles, admin notices(PUT, PATCH) | 미디어 라이브러리(S3, 썸네일, multipart) 이전 필요 |
| 대표 회원 쓰기 | owner/center-users(POST, PATCH), pt-sales | 작업 중 (work-c) |
| 대표 센터 가입 | owner/sign-up, owner/centers, business-numbers/verify | 외부 사업자 API, 센터 생성 이벤트 |
| 비밀번호 찾기(관리자) | admin/password-reset(+code) | Laravel 캐시, 메일 |
| 원문 열람 | admin conversations/inquiries original | 마스킹을 풀고 접근 기록을 남기는 응답 (보안상 출시 뒤) |
| 링크 미리보기 | lessons/{id}/link-preview, owner 동일, trainer/link-previews | 외부 URL 가져오기 (SSRF 방어 포함해 옮겨야 함) |

## 출시 전에 정해야 할 것

1. 요청 횟수·실패 횟수 제한(관리자/대표 로그인 5회/5분, 인증번호 발송, 경로별 분당 제한)이 Spring 메모리에 있다. 재시작하면 비고 PHP 와 합쳐지지 않는다. DB 나 Redis 로 옮길지 정한다.
2. Spring 운영 환경 변수를 PHP 와 같게 받아야 한다: `PROT_ENVIRONMENT=prod`(아니면 인증번호가 123456 고정), `JWT_SECRET`, `NCP_*`, `REVIEW_*`, `FIREBASE_CREDENTIALS`, `REVERB_*`, `APP_CLIENT_URL`, 스케줄러(`prot.scheduler.enabled`). 값은 문서에 적지 않는다.
3. 운영 데이터 복사본으로 읽기·쓰기 비교, 롤백 연습, 실제 FCM 발송 확인.
4. `scheduler` 는 PHP 의 `schedule:run` 과 동시에 켜면 알림이 두 번 나간다. 한쪽만 켠다.

## 비교 도구

- 읽기: `contract/compare.py`, 쓰기: `contract/write_compare.py`(느림) / `write_compare_fast.py`, 정기 실행: `contract/scheduler_compare.py`
- 쓰기 케이스: `contract/write-cases*.json` (세션별 파일)
- nginx 지도 검사: `python3 deploy/nginx/check.py routes.json --strict-cases`

## 결정 대기 (사용자 확인 필요, 기본값으로 두고 진행 중)

| 항목 | 기본값 | 필요한 것 |
|---|---|---|
| Spring 저장소 만들기와 PR 로 올리기 | 로컬에만 둠 | 저장소 생성 승인 (CI: `.github/workflows/ci.yml`) |
| 운영 트래픽을 Spring 으로 돌릴지 | 돌리지 않음 (PHP 출시) | 운영 데이터 복사본 비교, 롤백 연습 뒤 결정 |
| 로그인 실패·인증번호 횟수 제한 저장소 | Spring 메모리 (PHP 와 공유 안 됨) | DB 나 Redis 로 옮길지 |
| 운영 서버 환경 변수 | 로컬 값 없음 | 서버에서 `sh deploy/preflight.sh` 로 18개 점검 |
| nginx | `recursive_error_pages on;` 필요 | `deploy/nginx/site-example.conf` 참고 |
| 정기 작업(scheduler) | 꺼짐 | PHP 와 동시에 켜면 알림이 두 번 나감. 한쪽만 |
| 실제 FCM·Reverb 확인 | 못 함 | 운영과 같은 키로 실제 발송 확인 |

| PHP 저장소 작은 변경 | 없음 | 토스 이전 시 가짜 서버 시험을 위해 `TossPayments::BASE_URL` 을 설정에서 읽게 하는 PR (deploy/POST-RELEASE.md) |
