# PROT API (Spring Boot) 개발 메모

PHP(Laravel) 서버 `api.prot.co.kr` 를 Spring Boot 로 옮기는 작업. **한 번에 바꾸지 않고 경로 단위로 옮긴다.**
옮기는 동안 PHP 는 그대로 운영하고, 두 서버가 같은 MySQL 과 같은 스키마를 쓴다. 스키마 변경은 전환이 끝날 때까지 Laravel 마이그레이션 한 곳에서만 한다.

## 로컬 실행

```bash
docker compose up -d                        # MySQL 8 (3307)
# PHP 저장소에서 스키마와 데모 데이터를 넣는다
cd ../api.prot.co.kr
DB_CONNECTION=mysql DB_HOST=127.0.0.1 DB_PORT=3307 DB_DATABASE=prot DB_USERNAME=root DB_PASSWORD=root php artisan migrate --force
DB_CONNECTION=mysql DB_HOST=127.0.0.1 DB_PORT=3307 DB_DATABASE=prot DB_USERNAME=root DB_PASSWORD=root php artisan db:seed --force
# 같은 DB 를 보는 PHP 서버 (비교용, 8199)
DB_CONNECTION=mysql DB_HOST=127.0.0.1 DB_PORT=3307 DB_DATABASE=prot DB_USERNAME=root DB_PASSWORD=root php artisan serve --port=8199
# Spring (8080). JDK 21 필요
cd ../api-spring.prot.co.kr && JAVA_HOME=<jdk21> gradle bootRun
```

## 옮긴 경로 확인 (계약 테스트)

```bash
python3 contract/compare.py          # PHP(8199) 와 Spring(8080) 응답을 경로별로 비교
```

`contract/cases.json` 에 경로를 더한다. 데이터가 달라지는 경우는 `contract/scenarios/*.sql` 로 임시 데이터를 넣고 비교한 뒤 `*-undo.sql` 로 되돌린다.
**PHP 와 응답이 같을 때만 그 경로를 전환한다.** 메시지 문구, 필드 이름, 정렬, 페이지 링크까지 같아야 한다.

## 옮긴 경로

| 경로 | 상태 |
|------|------|
| GET /api/centers | 완료 (로그인한 계정의 위치 이용 기록 포함) |
| GET /api/centers/{id} | 완료 (로그인한 회원의 비콘 필드, X-Center-Id 처리 포함) |
| GET /api/notification-settings | 완료 (회원 전용 경로의 첫 사례: 접근 제어와 앱 사용 기록 확인용) |
| GET /api/points, /api/points/histories | 완료 (지금 센터 확인은 `center/CurrentCenter`) |
| GET /api/notices, /api/notices/{id} | 완료 (노출 대상, 게시 기간, 이미지 포함. 조회수 올리기 POST 는 쓰기라 PHP) |
| GET /api/users/me, /api/mypage | 완료 (지금 센터, 이용이 끝난 센터(unavailable_center), 센터 없음 포함) |
| GET /api/coupons, /api/user-coupons | 완료 (교환 가능 상태, 한 달 한도, 내 쿠폰 탭. 교환과 결제용 쿠폰은 쓰기·상품 판정이라 PHP) |
| GET /api/memberships/current, /api/pt-tickets/current | 완료 (지금 회원권, 지금 PT 이용권) |
| GET /api/blocks | 완료 (차단한 트레이너 목록) |
| GET /api/trainers/{id}/availabilities | 완료 (그 주 예약 가능 칸과 마감 칸. 격주 반복, 자정 종료 포함) |
| GET /api/trainers/{id}/availabilities/slots | 완료 (7일 시간 칸, 취소 마감. 현재 시각에 따라 달라지므로 비교 시 경계 시각에 주의) |
| GET /api/trainers/{id}/booking-options | 완료 (무료 체험 사용 여부, 대기 신청을 뺀 남은 횟수. 운영 여부는 `PROT_ENVIRONMENT=prod` 로 알린다) |
| GET /api/trainers, /api/trainers/{id} | 완료 (검색, 분야, 경력, 시간 조건, 가까운 시간순, 내 트레이너, 프로필. 목록 링크는 쿼리 문자열을 유지) |
| GET /api/trainers/{id}/reviews | 완료 (공개 리뷰, 작성자 이름 가리기, 내 리뷰 표시) |
| GET /api/inquiries, /api/inquiries/summary | 완료 (문의내역과 숫자 칸. 접수하기, 문의할 헬스장 목록은 PHP) |
| GET /api/lessons, /api/lessons/{id} | 완료 (마이피티 일정·지난 수업, 수업일지확인. 진행 중 수업의 경과 시간은 호출 시차로 1초 어긋날 수 있다) |
| GET /api/growth | 완료 (경험치, 칭호, 연속 출석 주. 대표 칭호 변경은 PHP) |
| GET /api/check-ins, /api/check-ins/reward | 완료 (출석 달력, 오늘 보상. 체크인 입장은 PHP) |
| GET /api/pt-bookings, /api/pt-bookings/{id} | 완료 (신청내역, 변경·취소 가능 판정 포함. 신청·변경·취소는 PHP) |
| GET /api/routines | 완료 (회원 루틴 카드) |
| GET /api/workouts/today, /api/workouts/{id} | 완료 (홈 운동 카드, 운동 진행 상황. 시작·일시정지·종료·세트 기록은 PHP) |
| GET /api/notifications, /api/notifications/summary | 완료 (회원 알림 목록, 칩 개수, 다가오는 일정. 읽음 처리는 PHP. 트레이너 알림은 아직) |
| GET /api/conversations, /api/conversations/{id}, /api/conversations/{id}/messages, /api/conversations/unread-count | 완료 (회원앱 대화 조회. 보내기·읽음·신고·대화 열기와 실시간(Reverb)은 PHP) |
| GET /api/user-coupons/for-payment | 완료 (결제 상품에 쓸 쿠폰, 추천 표시) |
| GET /api/lessons/{id}/satisfaction | 완료 (남기기는 PHP) |
| GET /api/pt-bookings/{id}/slots | 완료 (예약 변경 시간 칸, 거절 사유 문구 포함) |
| GET /api/consultations/available-times | 완료 (상담 신청은 PHP) |
| GET /api/inquiries/centers | 완료 (문의할 헬스장 목록, 위치 이용 기록 남김) |
| GET /api/trainer/trainers/me, /api/trainer/notification-settings | 완료 (트레이너앱 첫 경로. 트레이너 토큰만, 정지된 트레이너는 401) |
| GET /api/trainer/pt-products, /api/trainer/center-trainers | 완료 (등록·수정·추가는 PHP) |
| GET /api/trainer/home | 완료 (다음 수업, 읽지 않은 대화 수) |
| GET /api/trainer/notices, /api/trainer/notices/{id} | 완료 (노출 대상이 전체이거나 트레이너인 글(PHP PR #6 과 같게). 조회수 올리기는 PHP) |
| GET /api/trainer/notifications, /api/trainer/notifications/summary | 완료 (읽음 처리는 PHP) |
| GET /api/trainer/reviews, /reviews/summary, /satisfaction | 완료 (답글·나만 보기·확인은 PHP) |
| GET /api/trainer/settlement | 완료 |
| GET /api/trainer/payments | 완료 |
| GET /api/trainer/users, /api/trainer/users/{id} | 완료 (코칭 메모 수정은 PHP) |
| GET /api/trainer/routines, /routines/{id}, /exercises, /library-exercises | 완료 (저장·수정은 PHP) |
| GET /api/trainer/lessons | 완료 (상세·시작·종료는 PHP). 진행 중 수업의 경과 초가 1초 어긋날 수 있음 |
| GET /api/trainer/lessons/{id} | 완료 (시작·종료·일시정지·메모는 PHP) |
| GET /api/trainer/lesson-records, /api/trainer/lessons/{id}/journal-drafts | 완료 (진행 확인·임시저장은 PHP) |
| GET /api/trainer/availabilities | 완료 (등록은 PHP) |
| GET /api/trainer/pt-bookings, /api/trainer/pt-bookings/{id} | 완료 (수락·반려는 PHP) |
| GET /api/trainer/conversations, /conversations/{id}, /conversations/{id}/messages | 완료 (대화 열기·읽음·신고·보내기는 PHP) |
| GET /api/trainer/profile | 완료 (저장은 PHP) |
| GET /api/owner/owners/me, /api/owner/centers, /api/owner/center, /api/owner/subscription/payments | 완료 (대표 인증 기반: 비밀번호 변경 전 토큰 차단, 이용요금 미결제 센터 403. subscription 조회는 해지 종료 처리를 하는 GET 이라 PHP) |
| GET /api/owner/dashboard, /dashboard/trainer-timetable, /dashboard/lesson-journals | 완료 (이용요금 미결제 센터 403 도 PHP 와 같음을 확인) |
| GET /api/owner/center-hours, /membership-products, /pt-products, /exercises | 완료 (저장·수정은 PHP) |
| GET /api/owner/coupons, /points(+/summary, /center-users/{id}/histories), /user-coupons(+/summary) | 완료 |
| GET /api/owner/consultations(+/counts, /calendar) | 완료 (수락·반려는 PHP) |
| GET /api/owner/center-users(+/summary) | 완료 (상태 탭, 이름 검색, 이용권, 결제 포함) |
| GET /api/owner/center-trainers(+/summary) | 완료 |
| GET /api/owner/center-trainers/{id}/users(+/{userId}, /lessons, /routines) | 완료 (트레이너앱 회원 목록 조회를 같이 씀) |
| GET /api/owner/payments(+/summary, /{id}) | 완료 (영수증·기록·환불은 PHP) |
| GET /api/owner/notices(+/summary, /{id}) | 완료 (작성·수정·삭제는 PHP) |
| GET /api/owner/inquiries(+/summary, /{id}) | 완료 (답변은 PHP) |
| GET /api/owner/lessons/{id}, /api/owner/center/app-stats | 완료 (링크 미리보기는 PHP) |
| GET /api/owner/conversations/{id}/messages | 완료 (보내기는 PHP) |
| GET /api/admin/admins/me, /api/admin/centers(+/{id}) | 완료 (관리자 인증 기반: 역할별 403, 없는 id 는 404 가 먼저. 나머지 관리자 경로는 PHP) |
| GET /api/admin/users, trainers, owners (+/{id}) | 완료 (회원은 이름·연락처 마스킹, 정지·탈퇴 필터, 동의 기록) |
| GET /api/admin/center-trainers, center-users, memberships, pt-tickets (+/{id}) | 완료 |
| GET /api/admin/check-ins, membership-products, pt-products, exercises (+/{id}) | 완료 |
| GET /api/admin/routines, pt-bookings, consultations (+/{id}) | 완료 |
| GET /api/admin/trainer-profiles, trainer-certificates, reviews (+/{id}) | 완료 |
| GET /api/admin/notices, inquiries (+/{id}) | 완료 |
| GET /api/admin/conversations (+/{id}) | 완료 (원문 보기, 배정, 신고 처리는 PHP) |
| GET /api/admin/lessons (+/{id}) | 완료 (수정은 PHP) |
| GET /api/admin/center-app-stats, center-app-stats/summary | 완료 |
| GET /api/admin/payments, subscription-payments, admins, access-logs (+/{id}) | 완료 (환불, 등록, 수정은 PHP) |

## 인증

PHP(tymon/jwt-auth)가 발급한 JWT 를 그대로 읽는다 (`auth/JwtAuthFilter`). 로그인 화면과 토큰 발급은 아직 PHP 가 한다.

- 서명 HS256, **`JWT_SECRET` 환경 변수가 PHP 서버와 같아야 한다** (저장소에 두지 않는다)
- 확인하는 것: 서명, 만료·시작 시각(여유 0초), `prv`(sha1 of 계정 모델 → 회원/트레이너/대표/관리자), 블랙리스트, 지워진 계정
- 로그아웃·갱신한 토큰의 블랙리스트는 DB 테이블 `jwt_blacklists` 다 (PHP PR #5). 예전에는 PHP 서버의 파일 캐시라 Spring 이 읽을 수 없었다
- 토큰이 없거나 틀리면 로그인하지 않은 요청으로 넘긴다. 로그인이 필요한 경로만 401 `{"message":"로그인이 필요합니다.","status_code":401}`

**운영에 Spring 을 붙이기 전에**
1. PHP PR #5 가 운영(main)에 올라가 있어야 한다. 그 전에는 로그아웃 정보가 PHP 서버의 파일 캐시에만 있어 Spring 이 읽을 수 없다.
2. 운영 `.env` 의 `JWT_SECRET` 을 Spring 에도 같은 값으로 준다.
3. 운영 설정 확인 결과: `CACHE_DRIVER=file`, `QUEUE_CONNECTION=database`, `SESSION_DRIVER=file`, 블랙리스트 사용(기본값 true). 큐가 DB 라서 Spring 이 같은 `jobs` 테이블을 읽고 쓸 수 있다.
4. 배포가 매번 `artisan optimize:clear`(cache:clear 포함)를 돌려서, PR #5 전에는 배포 때마다 파일 캐시의 로그아웃 정보가 지워졌다. 그래서 옛 캐시에 남은 로그아웃은 이미 믿을 수 없고, **PR #5 를 올린 직후부터 PHP 와 Spring 의 로그아웃 동작이 같다** (예전에 생각한 "30일 기다리기"는 필요 없다). PR #5 이후 새 로그아웃은 DB 에 있어 배포로 지워지지 않는다.

## 테스트

```bash
JAVA_HOME=<jdk21> gradle test        # 검증 문구, 조사, 페이지 링크(Laravel 실제 출력과 비교), 토큰의 계정 종류
# 시험 JVM 시간대는 운영과 같은 Asia/Seoul. 다른 시간대에서도 통과하는지는 TEST_TZ=UTC gradle test 로 확인
python3 contract/compare.py          # PHP 와 응답 비교 (위 참고, 로그인 요청 포함)
python3 contract/usage_check.py      # 회원 전용 경로가 센터 앱 사용 기록을 PHP 와 같이 남기는지
```

관리자 비밀번호 찾기(메일) 케이스(`contract/write-cases-d-admin-reset.json`)는 가짜 SMTP 서버가 있어야 한다. PHP 와 Spring 이 같은 서버로 보내고, 인증번호는 도착한 메일에서 읽는다:

```bash
python3 contract/fake_smtp.py 2525 /tmp/fake-smtp.jsonl &     # 받은 메일을 한 줄씩 적는다
# PHP, Spring 둘 다 MAIL_HOST=127.0.0.1 MAIL_PORT=2525 MAIL_ENCRYPTION= MAIL_FROM_ADDRESS=a@b.test TEST_EMAIL=t@b.test APP_NAME=PROT APP_CLIENT_URL=http://localhost:3000 으로 띄운다
FAKE_SMTP_OUT=/tmp/fake-smtp.jsonl PHP_CACHE_DIR=<PHP>/storage/framework/cache/data python3 contract/write_compare_fast.py "관리자 비번찾기"
```

케이스의 `fresh`(PHP 캐시 폴더를 비움), `pre`, `post`(앞뒤 요청, `mail` 이면 인증번호를 `{MAILCODE}` 로), `mail_check`(보낸 메일을 DB 줄처럼 비교), `{RAND}`, `{RANDIP}` 는 `write_compare.py` 머리말 참고.

## 회원 전용 경로를 옮기는 법

1. `auth/UserRoutes.PATTERNS` 에 경로를 더한다. 이 경로에 PHP `UserMiddleware`(회원 토큰만, 정지된 회원 401)와 `RecordAppUsage`(센터 앱 사용 기록)가 자동으로 걸린다
2. 컨트롤러를 만들고, `contract/cases.json` 에 경로를 (토큰 종류별로) 더해 `compare.py` 로 비교한다
3. 데이터가 달라지는 경우는 `contract/scenarios/` 에 SQL 로 만든다 (예: `suspended.sql`, `notification-settings.sql`)

## 구조

- `common/` Laravel 과 같은 검증 메시지(`Rules`, `Josa`), 422·404 응답, 페이지네이션(`Paginator`)
- `auth/` PHP 가 발급한 JWT 읽기 (`JwtAuthFilter`), 계정 종류, 현재 로그인 계정
- `center/` 센터 목록·자세히보기
- 응답은 `Map` 으로 만든다 (필드 순서와 생략 규칙을 PHP Resource 와 똑같이 맞추기 위해)

## 쓰기 경로

쓰기는 `contract/write_compare.py` 로 비교한다. 같은 요청을 PHP 와 Spring 에 따로 보내고 응답과 DB 변경(요청마다 기준 DB 로 되돌린 뒤)을 모두 비교한다. 케이스는 `contract/write-cases.json`.

| 경로 | 상태 |
|---|---|
| PATCH /api/notification-settings, /api/trainer/notification-settings | 완료 (28건 같음). nginx 는 아직 GET 만 Spring 으로 보내므로 쓰기는 PHP 가 처리한다 |
| PATCH /api/notifications/{id}/read, /read-all, POST/DELETE /api/push-tokens (회원, 트레이너) | 완료 (54건 같음) |
| POST /api/notices/{id}/view, PATCH /api/users/me, POST /api/users/me/location-agreement, POST /api/trainer/trainers/me/location-agreement | 완료 (전체 79건 같음) |
| PATCH/DELETE /api/blocks, /api/trainer/blocks (차단) | 완료 |
| PATCH /api/trainer/users/{id}/coaching-memo | 완료 |
| 대표 설정: booking-cancel-policy, center/point, center/beacon, center-hours, center-exercises, 쿠폰(만들기, 수정, 노출, 삭제, 회수), 포인트 조정, 회원권 상품, PT 상품 | 완료 |
| 트레이너: PT 상품 4종, center-exercises, 리뷰 답글·나만보기·신고, satisfaction/check, 센터 선택 | 완료 |
| 회원: 리뷰 삭제·신고, 쿠폰 교환 | 완료 |
| 대표, 트레이너 센터 선택 | 완료 |
| 회원 운동(시작, 멈춤, 재개, 종료, 기록, 세트), 대표 칭호 | 완료 |
| 트레이너 수업(시작, 일시정지, 재개, 메모, 세트, 일지 운동·임시저장), 근무 센터 추가·나가기, 예약 변경 설정, 가능시간 삭제 | 완료 |
| 관리자: 상품·운동·루틴·후기·자격증·회원권·PT 이용권·상담·문의·체크인·수업·센터 트레이너·센터 회원 수정, 삭제, 회원·트레이너·대표 이름 수정과 정지, 문의·대화 담당자 배정, 관리자 계정 | 완료 (PHP 와 같음) |

PHP 에 남김(새 PHP 2026-12-26~27 반영): PT 신청·승인 30분 마감의 쓰기(신청, 시간 변경, 수락, 매분 자동 종료 pt-bookings:close-unapproved, 환불, 푸시)와 대표 PT 취소 규정 변경(시행일, 알림, 수업 확인 시간)은 푸시가 붙어 Spring 쪽 경로를 닫았다. 수업 확인(회원 확인, 자동 완료, 노쇼·복구, 대표 보류), 관리자 비밀번호 찾기(메일), 본사 공지, 대표 알림, 현장 결제 등록은 아직 옮기지 않았다.

PHP 에 남는 관리자 쓰기: 공지, PT 신청 수정(푸시), 센터 수정·삭제·구독 해지와 구독 결제 환불(결제), 회원·트레이너·대표 삭제(개인정보 지우기), 트레이너 프로필 수정(사진 올리기), 대화 신고 처리·원문 열람, 공용 순서·수정(/sequence, /order, /update).

PHP 에 남기는 쓰기: app-installs, app-install-clicks, client-errors (요청 횟수 제한, 접속 IP 기록이 걸려 있다). 푸시가 걸린 쓰기, 결제, 로그인, 업로드, 실시간은 뒤로 미룬다.

## 스키마 검사와 CI 스키마 갱신

Spring 은 DB 스키마를 바꾸지 않고(마이그레이션은 PHP 저장소), SQL 을 문자열로 직접 쓴다. PHP 에 열 이름 변경, 삭제 마이그레이션이 머지되면 운영에서야 깨질 수 있어 두 가지를 둔다.

- `contract/schema_check.py`: Spring 소스의 SQL 문자열(select, insert, update, delete)이 쓰는 테이블, 열이 DB 스키마(information_schema)에 모두 있는지 정적으로 확인한다. 없으면 `파일:줄: 스키마에 없음 테이블.열` 로 출력하고 종료 코드 1.
  - 로컬: `DB_CONTAINER=prot-c-mysql python3 contract/schema_check.py` (docker 안의 mysql) 또는 `DB_HOST DB_PORT DB_USER DB_PASS DB_NAME` 을 주고 실행.
  - 오탐은 `contract/schema_check_allow.txt` 에 `테이블.열` 또는 `파일:줄` 한 줄씩 적는다 (지금은 `information_schema`, `dual` 만).
  - 못 보는 것: 테이블 이름이 변수인 SQL, 조각으로 나뉘어 이어 붙이는 SQL 의 일부, 문자열 밖에서 만든 열 이름. 이런 곳은 시험과 계약 비교가 잡는다.
  - CI(`.github/workflows/ci.yml`)가 `contract/ci/schema.sql` 을 올린 MySQL 에 같은 검사를 돌린다. 그래서 PHP 마이그레이션이 바뀌면 아래대로 `schema.sql` 부터 갱신해야 검사가 최신 스키마를 본다.
- `contract/ci/schema.sql` 갱신 (PHP 마이그레이션이 늘거나 바뀐 뒤):
  1. PHP 저장소를 최신 `dev` 로 받아 둔다 (그 저장소의 브랜치는 바꾸지 않는다).
  2. `bash contract/ci/regen-schema.sh <PHP 저장소 경로>` — 새 `mysql:8.4` 컨테이너에 마이그레이션 전체를 적용하고 `--no-data` 로 덤프해 `contract/ci/schema.sql` 을 다시 쓴다. 끝나면 컨테이너를 지운다.
  3. `git diff contract/ci/schema.sql` 로 바뀐 열을 보고, `schema_check.py` 가 새로 알리는 곳이 있으면 Spring 쿼리를 고친 뒤 같이 커밋한다.
  (2026-12-28 PHP `dev` 1cf6e22, 마이그레이션 116개로 다시 만들었다. 열은 기존 파일과 같았고 덤프 형식만 달랐다.)

## 트랜잭션의 잠금 순서 검사

`python3 contract/lock_order_check.py` — 트랜잭션(`tx.execute`, `@Transactional`) 안에서 `for update`, `lock in share mode`, `for share` 보다 먼저 일반 SELECT 가 있는 곳을 찾는다 (같은 파일의 메서드 호출은 펼쳐서 본다).
REPEATABLE READ 에서는 트랜잭션의 첫 일반 SELECT 가 스냅샷을 잡는다. 그 뒤에 잠금을 기다렸다가 얻어도 일반 SELECT 는 스냅샷의 오래된 값을 주므로, 그 값으로 하는 검사(남은 횟수, 중복, 상태)가 통과해 버린다. 고치는 법: 잠글 행을 알아내는 조회는 트랜잭션 밖에서 하고, 잠금을 모두 잡은 뒤에 읽는다 (거절 문구의 우선순위는 그대로 둔다). 읽는 값이 그 앞의 잠금이 지키는 것이라 괜찮다고 확인한 곳은 트랜잭션 시작 줄 위에 `// lock-order-ok: 이유` 를 적는다.
한계: 다른 클래스의 메서드 안에서 하는 읽기와 잠금은 보지 못한다. 동시 시험은 `contract/race.py`.
