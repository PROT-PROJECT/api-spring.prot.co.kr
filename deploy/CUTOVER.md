# 운영 전환 런북 (PHP → Spring)

값(주소, 키, 비밀번호)은 이 문서에 쓰지 않는다. 환경 변수는 이름만 적는다. 이 문서는 운영 서버에 닿지 않는 준비물이고, 실제 전환은 사용자가 정한 날 아래 순서로 한다.

담당 표시: **[사용자]** 운영 서버, 스토어, 계정, 결제 대시보드 등 사람만 닿는 곳. **[AI]** 로컬 저장소와 로컬 DB. **[같이]** 사용자가 서버에서 실행하고 AI 가 결과를 읽어 판단.

> AI 는 운영 서버(ssh, 배포 스크립트, 운영 DB)에 접속하지 않는다. 서버에서 하는 명령은 사용자가 실행하고, 결과(값 없는 요약)만 AI 에게 알려 준다.

## 0. 전환 전에 정해 둘 것

| 항목 | 정할 내용 | 담당 |
|---|---|---|
| 날짜, 시간대 | 앱 심사 중에는 `main` 에 올리지 않는다(2026-12-26 결정). 이용이 적은 시간(새벽)에 시작 | 사용자 |
| 정기 작업 | 결정됨: PHP 크론 유지, Spring 스케줄러 꺼 둠 (6장) | 확정 |
| 백업 | 전환 직전 운영 DB 수동 덤프를 하나 받아 둔다 | [사용자] |
| 리허설 통과 | 아래 1번을 통과한 같은 커밋으로 전환한다 | [같이] |

## 1. 리허설 (운영 DB 덤프, 로컬)

1. **[사용자]** 운영 DB 를 덤프해 저장소 밖 폴더에 둔다 (`mysqldump` 한 스키마, `.sql` 또는 `.sql.gz`). 덤프에는 개인정보가 있다. 저장소 안에 두면 스크립트가 거부한다.
2. **[AI]** `bash deploy/rehearsal.sh <덤프 경로> --cleanup`
   - 새 MySQL 컨테이너(포트 3320)에 덤프를 올리고, 덤프에 없는 PHP 마이그레이션을 적용하고(몇 개가 빠졌는지 출력), PHP 와 Spring 을 띄워 `contract/compare.py` 읽기 3,170건을 비교한다.
   - 값은 가려서 비교한다(`MASK=1`). 요약 파일에는 상태 코드, 키 경로, 타입만 남고 응답 본문은 어디에도 저장하지 않는다. 컨테이너, 볼륨, 임시 폴더, 서버는 `--cleanup` 으로 끝날 때(중간에 실패해도) 지운다.
   - 실패가 나면 요약의 경로로 같은 경로를 시더 데이터로 재현해 고친다(덤프 값은 코드, 로그, PR 에 옮기지 않는다).
3. 마이그레이션이 하나라도 빠져 있었다면 그 목록이 곧 **전환 때 PHP 배포가 먼저 적용해야 할 것**이다. Spring 은 DB 스키마를 바꾸지 않는다(`ddl-auto` 없음). PHP 최신 `main` 이 운영에 먼저 올라가 있어야 한다. 지금 `jwt_blacklists`, `admins.password_changed_at`, `trainers.restored_at` 은 PHP `main` 에 없고 `dev` 에만 있다. 그래서 앱 심사가 끝난 뒤(그전에는 `dev` → `main` 을 하지 않는다) Spring 읽기 그룹을 켜기 전에 PHP `dev` 를 `main` 에 올려 배포하고 `php artisan migrate:status` 에 Pending 이 없는지 확인한다 (2장 선행 조건).
4. 통과 기준: 읽기 비교 전부 같음(또는 남는 차이를 사람이 보고 허용). 쓰기, 동시성은 로컬 시더 DB 로 이미 끝냈다(`write_compare.py`, `race.py` 16개 시나리오).

## 2. 사전 점검

**선행 조건 [사용자] (앱 심사가 끝난 뒤, Spring 읽기 그룹을 켜기 전):** PHP `dev` 를 `main` 에 올려 운영에 배포하고 `php artisan migrate:status` 에 Pending 이 없는지 본다. Spring 인증 필터가 `jwt_blacklists`, `admins.password_changed_at`, `trainers.restored_at` 을 읽는데 셋 다 지금은 PHP `dev` 에만 있어서, 없으면 로그인한 요청이 500 이 되고 nginx 는 502~504 만 PHP 로 되돌리므로 되돌아가지 않는다. 리허설은 덤프에 마이그레이션을 얹고 비교해서 통과한다.

1. **[사용자]** 새 Spring 인스턴스를 띄울 곳을 정한다(같은 서버의 컨테이너 또는 systemd. `deploy/README.md` 의 "컨테이너 / systemd" 참고). 메모리는 컨테이너 1GiB 이상 권장(512MiB 는 부하를 오래 주면 OOM 킬이 나 권장하지 않는다), `JAVA_OPTS` 기본값 그대로(측정표와 이유는 README).
2. **[사용자]** 환경 변수를 PHP `.env` 와 같은 값으로 새 인스턴스에 넣는다. 이름 목록과 확인은 `deploy/preflight.sh` (값은 출력하지 않고 있음/없음만 보여 준다). 반드시 같아야 하는 것:
   - `JWT_SECRET` (PHP 가 발급한 토큰을 Spring 이, 그 반대도 받아야 한다)
   - `PROT_ENVIRONMENT=prod` (아니면 인증번호 문자가 나가지 않는다. `EnvironmentGuard` 가 시작을 막기도 한다)
   - DB 접속(`SPRING_DATASOURCE_*`), NCP SENS, Firebase, Reverb, 토스(결제) 값
   - 관리자 비밀번호 찾기 메일: `MAIL_HOST`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS`, 제목의 `APP_NAME` (암호화는 `MAIL_ENCRYPTION` 이 아니라 포트로 정한다)
   - 사진: `AWS_BUCKET`, `PROT_MEDIA_BASE_URL` (S3 키는 서버 IAM 역할이면 `AWS_*` 를 생략할 수 있다)
   - 사업자 확인, 공휴일 `NTS_SERVICE_KEY`, 구독 `TOSS_BILLING_SECRET_KEY`
   - `APP_KEY`(PT 건강정보. PHP 와 같은 값. 2026-12-29 Spring 서버에도 두기로 정했다. 개발 서버에 먼저 넣고 시험하며 값은 환경 파일에만 둔다. 없으면 그 4개 라우트는 PHP 로 넘어간다)
   - 소셜 로그인 `KAKAO_*`, `APPLE_*` (비면 해당 로그인만 거절). `SOCIAL_TOKEN_KEY`(base64 32바이트)는 Apple 로그인을 쓰면 필수다. 없거나 길이가 틀려도 로그인은 되지만 탈퇴 때 Apple 토큰 철회(스토어 심사 요건)가 조용히 빠지고 로그에도 남지 않는다. 필수와 선택의 전체 목록, 이 경고는 `preflight.sh` 가 보여 준다
   - `PROT_SCHEDULER_ENABLED` 는 **6번 결정 전까지 `false`**. `prot.scheduler.trigger` 는 운영에 절대 넣지 않는다(시험용 `/internal` 경로가 열린다).
3. **[사용자]** `bash deploy/preflight.sh` 가 모두 통과하는지 확인.
4. **[사용자]** nginx 에 `deploy/nginx` 의 파일을 놓고(`prot-routes.conf` 는 `gen.py` 로 만든 것), 서버 블록에 `recursive_error_pages on;` 과 `server_tokens off;` 가 있는지, `/actuator`, `/internal` 은 전달하지 않는지 확인(`site-example.conf`). `prot-switch.conf` 대신 `prot-switch-cutover.conf` 를 include 한다 (모든 그룹이 PHP 로 시작한다).
5. **[사용자]** `nginx -t` 통과 후 reload. 이 시점은 아직 모든 요청이 PHP 로 간다(변화 없음).

## 3. 새 인스턴스 시작과 상태 확인

1. **[사용자]** Spring 인스턴스 시작. 로그에 DB 주소, 비밀번호, 토큰이 찍히지 않는다(`SafeLog`, 시험 완료). 시작은 3~5초.
2. **[사용자]** `/actuator/health` 가 `UP`. 서버 안(내부)에서만 열려 있다. nginx 로는 나가지 않는다.
3. **[사용자]** 서버 안에서 읽기 하나를 Spring 에 직접 보낸다(예: `/api/centers`). 200 이면 다음으로. 토큰을 붙인 읽기 하나(PHP 가 발급한 시험 계정 토큰, 예: 회원 토큰으로 `/api/notifications/summary`)도 200 이어야 한다. 이 요청은 위 선행 조건의 마이그레이션이 없으면 500 이 난다 (`/api/centers`, health 는 토큰이 없어 못 잡는다).
4. 읽기 라우트는 Spring 이 죽으면 nginx 가 PHP 로 되돌린다(502/503/504). 그래서 3번이 실패해도 서비스는 영향이 없다.

> **W5 를 켜기 전:** Spring 서버에 PHP 와 같은 `APP_KEY` 가 있어야 한다. 없으면 2단계 인증을 등록한 관리자가 로그인하지 못한다.

> **쓰기 그룹(W1~W5)을 켜기 전 선행 조건 (2026-12-28 발견):** 웹 화면은 GET 이 아닌 요청을 모두 `multipart/form-data` 로 보내고 PATCH 는 POST + `_method=patch` 로 보낸다(`lib/util/axiosInstance.js`). Spring 의 `RequestNormalizeFilter` 가 이를 PHP 처럼 받도록 고친 뒤(multipart 글 필드를 중첩, 빈 값 null 로 풀고 `_method` 로 메서드를 바꿈), `MODE=multipart` 쓰기 비교가 JSON 모드와 같게 나와야 한다. nginx 지도는 `gen.py` 가 PATCH 경로의 POST 를 "PHP 의 POST, PATCH 라우트가 모두 Spring 에 있을 때만" Spring 으로 보낸다(`php-routes.txt` 로 PHP 라우트를 안다). PHP 라우트가 바뀌면 `gen-php-routes.py` 로 `php-routes.txt` 를 다시 만들고 `gen.py`, `check.py` 를 돌린다. 읽기 그룹(R1~R4)은 영향이 없다.

## 4. 그룹별로 켜기 (`prot-switch-cutover.conf`)

켜는 방법은 한 가지다. **켤 그룹의 줄만 지우고 `nginx -t && nginx -s reload`**. 줄은 서로 겹치지 않는다(모든 라우트가 줄 하나에만 걸리는 것을 `python3 deploy/nginx/groups.py` 와 CI 가 확인한다). 한 단계씩 켜고 아래 "지켜볼 것"을 5~10분 보고 다음으로 간다. 한 번에 두 단계를 켜지 않는다.

| 순서 | 줄 | PHP 라우트 | Spring 처리 | Spring 전용 | 위험 | 비고 |
|---|---|---|---|---|---|---|
| R1 | 관리자 읽기 | 58 | 58 | 4 | 가장 낮음 | 사용자가 거의 없음 |
| R2 | 대표 읽기 | 54 | 54 | 12 | 낮음 | 대표 웹 화면 |
| R3 | 트레이너앱 읽기 | 38 | 38 | 3 | 중간 | |
| R4 | 회원앱, 공통 읽기 | 53 | 53 | 5 | 높음(사용자가 가장 많음) | 센터 목록, 트레이너 목록, 예약 가능 시간 등 |
| W1 | 관리자 쓰기 | 80 | 80 | 5 | 낮음 | 로그인, 비밀번호 찾기 제외(W5) |
| W2 | 대표 쓰기 | 57 | 50 | 26 | 중간 | 가입, 로그인 제외. 회원 등록, 이용권, 구독 |
| W3 | 트레이너앱 쓰기 | 57 | 52 | 6 | 중간 | |
| W4 | 회원앱, 공통 쓰기 | 48 | 43 | 11 | 높음 | 예약, 결제 확인(`spring_x`) |
| W5 | 로그인, 가입, 인증번호, 로그아웃, 소셜 로그인(회원, 트레이너), 관리자 비밀번호 찾기 | 24 | 24 | 5 | 마지막 | 로그인 실패 횟수 제한은 서버마다 따로 센다. 켜는 순간 PHP 에서 쌓인 횟수는 이어지지 않는다 |
| 합계 | | 469 | 452 | 77 | | |

**라우트 수의 뜻:** (메서드, 경로) 쌍이다. `deploy/nginx/php-routes.txt`(PHP `route:list`)에서 HEAD 를 빼고 경로 변수를 `{}` 로 합쳐 센다. "Spring 처리"는 지도(`prot-routes.conf`)가 Spring 으로 보내는 수다. 모자란 17개(W2 7, W3 5, W4 5)는 Spring 핸들러가 없는 실시간 채팅 13개(대화 생성, 메시지, 읽음, 신고, `broadcasting/auth`)와 토스 4개(구독 카드, 구독 결제, 토스 키 저장·삭제)이고, 줄을 지워도 PHP 로 간다. 숫자는 전환 때 `python3 deploy/nginx/groups.py` 로 다시 뽑는다.

"Spring 전용"은 PHP 에 없는 경로 36개다. 목록은 `python3 deploy/nginx/groups.py` 가 보여 준다(관리자 접근 요청, 대표 정산·지점 이전·회원 가져오기, 소셜 연결 목록·추가·해제, 연락처 연결 2, 카카오·Apple 로그인과 복구 3, 트레이너 소셜 로그인 `/api/trainer/social/kakao|apple`(W5)과 연결 `/api/trainer/social/link`(W3) 등). 이 경로는 PHP 에 없어서 그 그룹의 줄이 있는 동안에는 PHP 로 가 404 가 난다. 소셜 로그인과 연락처 연결을 쓰는 새 앱을 내기 전에 W3, W4, W5 가 켜져 있어야 한다.

`fallback-501.txt` 의 19줄(토스 15, PT 건강정보 4)은 Spring 이 501 을 내면 PHP 가 받는다(Spring 이 아직 못 하는 경우만 PHP 로 간다. 건강정보 4개는 `APP_KEY` 가 없을 때만). `php-only.txt` 는 비어 있다(영구히 PHP 로 둘 Spring 핸들러가 없다).

**담당:** 각 단계 모두 **[사용자]** 가 서버에서 줄을 지우고 reload 한다. **[AI]** 는 단계마다 사용자가 알려 준 지표(아래)와 로컬 재현으로 판단을 돕는다. 쓰기 그룹은 읽기 그룹이 하루 이상 문제없이 돈 뒤에 켜기를 권한다.

### 단계마다 지켜볼 것

| 지표 | 정상 | 어디서 |
|---|---|---|
| nginx 응답 코드 5xx 비율 | 켜기 전과 같음 | nginx 로그 (`X-Backend` 헤더에 어디로 갔는지 나온다) |
| Spring 로그의 `ERROR` | 없음. 값은 없고 클래스와 sqlState 만 나온다 | Spring 로그 |
| Spring → PHP 되돌림(읽기 5xx 폴백) | 거의 없음 | nginx 로그의 `X-Backend` |
| 501 폴백 | `fallback-501.txt` 의 경우에만 | nginx 로그 |
| 응답 시간 | 켜기 전과 같거나 빠름(로컬 측정에서 Spring 이 PHP 보다 느린 경로 없음) | nginx 로그 |
| DB 연결 수, 데드락 | 안정. Spring 풀 크기 기본값 | MySQL |
| 메모리(컨테이너) | 측정 기준 최대 약 300MiB | docker stats |
| 알림, 결제(쓰기 단계) | 푸시, 토스 결제 정상 | 사용자가 직접 한 건씩 확인 |

## 5. 되돌리기

| 상황 | 방법 | 시간 |
|---|---|---|
| 한 그룹이 이상 | 그 그룹의 줄을 다시 넣고 `nginx -t && nginx -s reload` | 즉시 |
| 한 경로만 이상 | `prot-switch.conf` 방식으로 그 경로 한 줄만 `1` 로 | 즉시 |
| 전부 | 이 파일의 모든 줄을 되돌린다(= 처음 상태). 또는 nginx 설정을 전환 전 것으로 | 즉시 |
| 영구히 PHP 에 둘 경로 | `php-only.txt` 에 추가 → `gen.py` → `prot-routes.conf` 배포 | 배포 필요 |
| 로그인이 이상 | W5 줄만 되돌린다. 토큰은 PHP, Spring 둘 다 받으니 기존 로그인은 유지 | 즉시 |

되돌려도 사용자는 다시 로그인할 필요가 없다(같은 `JWT_SECRET`). 쓰기 요청은 Spring 이 죽어도 PHP 로 자동 재시도하지 않는다(이중 실행 방지). 쓰기 도중 Spring 이 죽으면 그 요청은 5xx 가 나고, 앱이 다시 시도하도록 둔다.

### 데이터를 되돌려야 하나

대부분 아니다. PHP 와 Spring 은 **같은 DB** 를 쓰고, 둘이 같은 테이블에 같은 의미로 쓴다(쓰기 비교로 DB 상태까지 같음을 확인). 그래서 되돌려도 지울 데이터는 없다. 예외:

- **정기 작업이 두 곳에서 돈 경우**: 알림이 두 번 나가거나 구독이 두 번 청구될 수 있다. 6번대로 한쪽만 켠다. 이중 청구는 토스 쪽 취소가 필요하다 **[사용자]**.
- **로그인 실패 횟수, 요청 한도(분당 500, `ApiThrottleFilter`)**: 인스턴스 메모리에 세서 PHP 와, 인스턴스끼리, 재시작 사이에 나누지 않는다(저장소는 서버 메모리로 정했다(2026-12-28, Redis 는 붙이지 않는다)). 켜고 끄는 순간 한도가 잠깐 초기화되는 것이 전부다. 로컬 계약 시험처럼 한 계정으로 몰아 보낼 때만 `PROT_API_THROTTLE_PER_MINUTE` 로 올리고 운영에는 넣지 않는다.
- **로그아웃한 토큰(블랙리스트)**: 둘 다 `jwt_blacklists` 테이블을 본다(양방향 로그아웃, 재발급 시험 112건 일치, `contract/blacklist.py`). 단 PHP 는 이 테이블로 옮기기 전에 파일 캐시에 쌓인 로그아웃 토큰도 읽는데(`getLegacy`) Spring 은 못 읽는다. 토큰 수명(30일)이 지나면 사라지는 차이이고, 운영 배포마다 `cache:clear` 가 캐시를 지우므로 영향은 이미 거의 없다. 만료 행 정리는 PHP 크론(`jwt-blacklist-prune`)이 계속 한다.
- **Spring 이 쓴 새 행의 형식**: 비교로 같음을 확인했다. 되돌린 뒤 PHP 가 읽다가 깨지는 경우가 보이면 그 경로를 `php-only.txt` 에 두고 알려 준다.

## 6. 정기 작업 (PHP `schedule:run` → Spring)

PHP 정기 작업 23개 가운데 Spring 이 옮긴 것은 **19개**다 (모두 꺼짐. `prot.scheduler.enabled=true` 일 때만 돈다).

| Spring 에 있음, 꺼짐 (19) | Spring 에 없음, 계속 PHP 가 해야 함 (4) |
|---|---|
| lesson-reminders, routine-reminders, notices:push, hq-notices:publish, membership-pauses:notify-ended, points:notify-expiring, coupons:notify-expiring, lessons:auto-confirm, pt-bookings:close-unapproved, check-ins:close-open, points:expire, model:prune ×2(알림 04:00, 기록 6모델 04:10), jwt-blacklist-prune(04:20), queue:prune-failed(00:00), holidays:sync(공공데이터포털, `scheduler/HolidaySync`, 키 `NTS_SERVICE_KEY` 는 사업자 확인과 같다), pt-health:purge(건강정보), accounts:erase-withdrawn(`scheduler/WithdrawnAccountEraser`), check-ins:purge-retained(05:30, `scheduler/CheckInRetention`) | **subscriptions:charge**, subscriptions:confirm-payments, subscriptions:end-canceled, payments:close-unconfirmed-orders |

그래서 **PHP 의 `schedule:run` 크론을 통째로 끄면 구독 청구가 멈춘다.**

**결정 (A, 2026-12-28): 방법 1.** PHP 크론(`schedule:run`)은 그대로 두고, Spring 은 `PROT_SCHEDULER_ENABLED=false` 로 둔다. 나머지 4개는 출시 뒤 토스, 구독과 같이 Spring 으로 옮긴 다음 이 장을 다시 쓴다.

- **탈퇴 계정 삭제(`accounts:erase-withdrawn`)는 PHP 가 맡는다.** Spring 의 `WithdrawnAccountEraser` 는 삭제 목록 기록, 대표의 구독 정리, 빌링키 삭제를 하지 않는다. Spring 이 먼저 완료 표시를 하면 PHP 가 그 일을 건너뛰므로, 이 세 가지를 Spring 에 옮기기 전에는 Spring 스케줄러를 켜지 않는다.
- 이 결정이면 **정기 작업 인계 단계는 전환 때 없다.** PHP 크론을 끄지 않고, Spring 에서 스케줄러를 켜지 않는다. 중복도 공백도 생기지 않는다.
- **[사용자]** 전환 때 확인할 것: Spring 인스턴스 환경에 `PROT_SCHEDULER_ENABLED` 가 없거나 `false` 인지(`preflight.sh` 가 꺼짐/켜짐을 보여 준다), PHP 서버의 `crontab` 이 그대로인지.
- **[AI]** Spring 의 정기 작업 19개 코드와 `SchedulerLeader` 는 켜지 않은 채 남는다. 나중에 옮길 때 쓰는 시험(`scheduler_compare.py`, 2 인스턴스 중복 0)은 이미 있다.
- 나중에 옮길 때의 순서(참고): 남은 4개를 Spring 에 옮기고 비교 → PHP `Kernel.php` 에서 옮긴 작업을 환경 변수로 끄는 변경(스위치는 `config()` 로 읽는다)을 `main` 에 배포 → PHP `.env` 에서 끄고 `php artisan optimize` (운영은 설정을 캐시해서 `.env` 만 고치면 적용되지 않아 두 곳에서 같이 돈다) → Spring `PROT_SCHEDULER_ENABLED=true` → 로그 확인. "정기 작업 실행" 은 DEBUG 로그라 `LOGGING_LEVEL_KR_CO_PROT_API_SCHEDULER=DEBUG` 를 잠깐 넣어야 보이고, 매분 도는 작업이 4개라 매분 네 줄이 찍힌다. PHP 와 Spring 이 같은 작업을 **동시에** 돌리면 알림이 두 번 가고 구독이 두 번 청구될 수 있다. 되돌리기는 켠 순서의 반대.

## 7. 전환 직후 정리

- **[사용자]** 며칠 뒤 `prot-switch-cutover.conf` 가 모두 비어 있고 문제가 없으면 PHP 의 해당 라우트는 계속 두되(되돌림용) 코드 삭제는 별도 결정.
- **[AI]** `MIGRATION-STATUS.md` 의 상태표를 갱신한다.
- **[사용자]** 리허설 덤프 파일은 로컬에서 안전하게 지운다. `bash deploy/rehearsal.sh --cleanup` 은 컨테이너, 볼륨, 임시 폴더만 지운다.
