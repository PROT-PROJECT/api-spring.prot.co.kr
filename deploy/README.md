# nginx 로 PHP 와 Spring 나누기

nginx 가 (메서드, 경로) 로 Spring 과 PHP 를 고른다. 지도는 `auth/*Routes.java` 가 아니라 컨트롤러의 매핑(`@GetMapping`, `@PostMapping`, `@PatchMapping`, `@PutMapping`, `@DeleteMapping`, `@RequestMapping`)에서 만든다. Spring 핸들러가 있는 (메서드, 경로)만 Spring 으로 가고 나머지(옮기지 않은 것, 결제, 로그인 등)는 PHP 다.

| 지도 값 | 대상 | Spring 이 죽으면 |
|---|---|---|
| `spring` | GET, HEAD | PHP 로 되돌린다 (502, 503, 504) |
| `spring_w` | POST, PATCH, PUT, DELETE | 되돌리지 않고 502 를 준다 (처리 도중 죽었으면 PHP 가 한 번 더 실행해 이중 반영될 수 있다) |
| `php` | 나머지 | - |

| 파일 | 내용 |
|---|---|
| `nginx/gen.py` | 컨트롤러 매핑에서 지도 `prot-routes.conf` 를 만든다. 핸들러를 옮기면 다시 돌린다 |
| `nginx/php-only.txt` | Spring 핸들러가 있어도 PHP 에 남길 `METHOD 경로` (영구). 고치면 gen.py 를 다시 돌린다 |
| `nginx/prot-routes.conf` | 자동 생성. 직접 고치지 않는다 |
| `nginx/prot-switch.conf` | 되돌리기 스위치. 한 줄 더하고 `nginx -s reload` 하면 바로 PHP 로 돌아간다 |
| `nginx/site-example.conf` | 기존 server 블록에 더할 부분 (예시, 운영 nginx 에서는 시험하지 않았다) |
| `nginx/check.py` | PHP 라우트 전체와 지도를 메서드별로 맞춰 본다 |
| `nginx/groups.py` | 전환용 스위치(`prot-switch-cutover.conf`)의 그룹 줄(R1~W5)별 라우트 수와 Spring 전용 경로를 세고, 라우트가 줄 하나에만 걸리는지 검사한다 (CI 의 fresh.py 가 같이 돌린다) |
| `nginx/test-local.conf` | 로컬 docker 시험용 |

## 보관 기간이 지난 회원 계약서 지우기 (`ContractRetention`, 매일 04:30)

이용이 끝난 날(환불·삭제한 날, 휴회 연장을 반영한 만료일, 기간 없는 PT 는 횟수를 다 쓴 날)부터 5년이 지난 계약서 행을 지운다. 서명이 필수가 아닌 서명 전 계약서도 같은 기준이고, 서명 전인 필수 계약서는 둔다. 끝난 날을 알 수 없거나 환불을 확인 중이면 두고, 이용권·결제 기록은 건드리지 않는다.
**되돌릴 수 없어 기본은 지울 건수만 로그에 남긴다.** 환경 파일에 `PROT_CONTRACT_RETENTION_ERASE=true` 를 넣어야 지운다.
Spring 정기 작업이 꺼져 있으면(기본) 삭제도 건수 로그도 돌지 않는다. 정기 작업을 PHP 에서 Spring 으로 옮긴 뒤에 돈다.

## 이용이 끝난 지점 자료 지우기 (`ClosedCenterEraser`, 매일 04:00)

해지로 끝난 지점을 자료 내려받기 30일이 지난 뒤 지운다. 결제, 계약 기록은 남기고 출석은 분리해 1년 둔다. 남은 이용권이 있는 지점은 지우지 않는다. 계정을 쓰는 회원의 출석은 누적 출석일이 줄지 않게 남긴다.
**되돌릴 수 없어 기본은 지울 건수만 로그에 남긴다.** 며칠 로그를 확인한 뒤 환경 파일에 `PROT_CLOSED_CENTER_ERASE=true` 를 넣어야 지운다. 지운 건수는 `center_data_erasures` 표에 남는다.

## 라우트를 옮길 때

1. 컨트롤러에 핸들러를 만들고 `contract/write-cases*.json` 에 쓰기 비교 케이스를 넣어 PHP 와 같게 맞춘다 (쓰기는 케이스가 없으면 check.py 가 막는다)
2. `python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf`
3. `php artisan route:list --json --path=api > routes.json` 후 `python3 deploy/nginx/check.py routes.json --strict-cases` (오류 없이 끝나야 한다)

검증이 덜 된 쓰기를 열기 싫으면 `php-only.txt` 에 적는다.

## 되돌리기 (롤백)

가장 빠른 것부터. 모두 `prot-switch.conf` 의 `map "$request_method:$uri" $prot_disabled { ... }` 안에 줄을 더하고 `nginx -t && nginx -s reload`. 키는 `메서드:경로` 다.

1. 쓰기 전체를 PHP 로 (Spring 쓰기에 문제가 있을 때): `"~^(POST|PATCH|PUT|DELETE):" 1;`
2. 경로 하나, 모든 메서드: `"~^[A-Z]+:/api/admin/payments" 1;`
3. 경로 하나, 쓰기만: `"~^(POST|PATCH|PUT|DELETE):/api/admin/payments" 1;`
4. 전부 PHP 로 (Spring 을 거치지 않는다): `"~^" 1;`
5. 로그인, 가입만 PHP 로: `"~^POST:/api/((trainer|owner)/)?(sign-in|sign-up|renew-token|logout)" 1;` 과 `"~^POST:/api/admin/login" 1;` (로그인 실패 횟수 제한은 서버마다 따로 센다. Spring 이 받으면 PHP 쪽 횟수와 합쳐지지 않는다)
6. 영구: `php-only.txt` 에 적고 gen.py 를 다시 돌려 배포

주의:
- Spring 이 죽으면 GET 은 자동으로 PHP 가 받는다. 쓰기는 자동으로 돌아가지 않으니 1번을 한다.
- 404 나 500 은 되돌리지 않는다.
- 쓰기를 PHP 로 돌려도 Spring 이 이미 반영한 데이터는 같은 DB 이므로 그대로 보인다 (DB 는 하나다).
- 되돌린 뒤 `X-Backend` 헤더가 있는 시험 환경이면 `dis=1` 로 확인한다.
- 점검: 스위치 줄을 지우고 reload 하면 원래대로 Spring 으로 돌아간다.

## 로컬 시험

```
docker run -d --name prot-nginx-test -p 8300:8300 \
  -v "$PWD/deploy/nginx/test-local.conf:/etc/nginx/nginx.conf:ro" \
  -v "$PWD/deploy/nginx:/etc/nginx/prot:ro" nginx:alpine
python3 contract/compare.py http://localhost:8199 http://localhost:8300     # 읽기
```

쓰기는 `contract/write_compare.py` 로 Spring 과 PHP 를 직접 비교한다. nginx 분기는 `X-Backend` 헤더로 본다 (2026-12-27: 토큰을 붙인 `PATCH /api/notification-settings` 가 `spring_w` 로 가 Spring 이 받고 DB 가 바뀌는 것을 확인).

2026-12-23 결과 (읽기만, 쓰기 분기 전): 3038건 중 3032건 같음 (나머지 6건은 로컬 PHP 에 PR #6, #7 이 없는 차이). 되돌리기 스위치도 확인했다.

## 특정 경우에만 501 을 내는 라우트 (토스 결제 등)

Spring 에 토스 연동이 없어서, 일부 라우트는 토스 결제가 얽힌 요청에만 HTTP 501 을 낸다 (`deploy/nginx/fallback-501.txt` 에 "METHOD 경로" 한 줄씩). gen.py 는 이 라우트를 `spring_x` 로 지도에 넣고, nginx 는 501 을 받으면 같은 요청(메서드, 헤더, 본문 그대로)을 PHP 로 다시 보낸다. 501 은 Spring 이 아무것도 바꾸기 전에 내는 응답이어야 한다 (바꾼 뒤에 내면 PHP 가 한 번 더 실행한다).

- 이 되돌리기와 GET 의 502/503/504 되돌리기는 server 에 `recursive_error_pages on;` 이 있어야 동작한다 (site-example.conf 참고). 빠지면 nginx 의 502, 501 이 그대로 나간다.
- 2026-12-27 시험: 가짜 Spring(항상 501)과 가짜 PHP 앞에 nginx 를 두고 `PATCH .../refund` 를 보냈더니 PHP 가 같은 메서드, Authorization, 본문(200KB 포함)을 받았다.
- 롤백: `prot-switch.conf` 에 그 경로 줄을 더하면 처음부터 PHP 로 간다. 이 라우트를 영구히 PHP 로 두려면 `php-only.txt` 에 적고 gen.py 를 다시 돌린다 (그러면 `fallback-501.txt` 줄은 지운다).

## 운영 환경 변수 (인증, 문자)

Spring 이 인증번호를 문자로 보내려면 `PROT_ENVIRONMENT=prod`(이 값이 아니면 문자를 보내지 않는다. 인증번호 123456 고정은 `local`, `dev` 로 지정한 곳만이고, 값이 없거나 다른 값이면 매번 새로 만든다), `NCP_ACCESS_KEY`, `NCP_SECRET_KEY`, `NCP_SENS_SERVICE_ID`, `NCP_SENS_FROM`, 심사용 `REVIEW_CONTACTS`, `REVIEW_CODE`, 토큰용 `JWT_SECRET`, `JWT_TTL` 이 PHP 와 같은 값이어야 한다. 문자 호출은 `contract/fake_sens.py` 가짜 서버(`PROT_SMS_BASE_URL`)로 시험했다.

## 긴급 신고 문자

긴급 신고(대화 신고 가운데 성적인 내용, 사기·개인정보)가 들어오면 Spring 이 1분 안에 프로티 관리자와 지점 대표에게 문자를 보내고, 30분 뒤에도 확인이 없으면 관리자에게 한 번 더 보낸다 (PHP 에는 없다, `admin/UrgentReportAlert`).

- `URGENT_REPORT_ADMIN_CONTACTS`: 관리자 번호(쉼표로 구분). **비우면 대표에게도 보내지 않는다(기능 꺼짐).** `PROT_SCHEDULER_ENABLED` 와는 상관없다.
- 실제 발송은 `PROT_ENVIRONMENT=prod` 일 때 모든 번호, 그 밖에는 `SMS_TEST_CONTACTS` 에 있는 번호만. `NCP_*` 4개가 필요하다.
- 표 `urgent_report_alerts`(PHP 마이그레이션 2027_01_12)가 먼저 있어야 한다.
- 문자 업체를 솔라피로 바꿀 때: PHP `.env` 와 Spring 환경에 `SMS_PROVIDER=solapi`, `SOLAPI_API_KEY`, `SOLAPI_API_SECRET`, `SOLAPI_FROM`(등록한 발신번호)을 넣는다. 그러면 `NCP_*` 는 필요 없다.

## 관리자 비밀번호 찾기 (메일)

`POST /api/admin/password-reset/code`, `POST /api/admin/password-reset` 이 인증번호를 메일로 보낸다(SMTP, 새 의존성 `spring-boot-starter-mail`). 환경 변수는 PHP `.env` 와 같은 이름이다: `MAIL_HOST`, `MAIL_PORT`(기본 587), `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS`, `MAIL_FROM_NAME`, 제목의 앱 이름 `APP_NAME`. 암호화는 PHP(Laravel 13)와 같게 `MAIL_ENCRYPTION` 을 읽지 않고 포트로 정한다: 465 면 SSL, 그 밖에는 서버가 STARTTLS 를 내놓을 때만 쓴다(그래서 PHP `.env` 를 그대로 옮기면 된다). 로컬(`APP_CLIENT_URL` 에 localhost, 127.0.0.1)에서는 받는 사람이 `TEST_EMAIL` 로 바뀌고, 운영이 아니면 제목 앞에 `[로컬]`, `[개발]` 이 붙는다(PHP 와 같다).

- 인증번호와 틀린 횟수, 요청 횟수는 서버 메모리에 있다 (PHP 는 파일 캐시라 서로 보이지 않는다). 두 경로를 같은 시점에 한꺼번에 Spring 으로 돌리므로 한 번의 흐름은 한쪽에서 끝난다. 전환, 되돌리기 중에 받은 인증번호는 쓸 수 없어 다시 받으면 된다. 서버를 재시작해도 비워진다.
- `contract/fake_smtp.py` 가짜 SMTP 서버로 PHP 와 Spring 이 보낸 메일(받는 사람, 제목, 본문)을 같게 비교했다 (`write-cases-d-admin-reset.json`, 실행은 `FAKE_SMTP_OUT`, `PHP_CACHE_DIR` 환경 변수, DEVELOPMENT.md 참고).

## 정기 작업: 오래된 기록 정리 (옮김, 꺼짐)

`prot.scheduler.enabled=true` 일 때만 돈다. PHP 크론이 계속 도는 동안은 켜지 않는다 (같은 일을 두 번 해도 데이터는 같지만 불필요하다). 시각은 PHP Kernel 그대로(서울): 알림 정리 04:00, 기록 6모델 정리 04:10, jwt 블랙리스트 04:20, 실패한 작업 정리 00:00. 한 번에 1000개씩 지운다. 시험은 `contract/scheduler_compare.py` 와 `contract/scheduler-cases-d.json`(경계 앞뒤, 빈 표, 2500건).

## 알아 둘 것

- nginx 는 설정 값 하나가 4096 자를 넘으면 읽지 못해 정규식을 여러 줄로 나눴다.
- 옮기지 않은 GET: `/log-viewer/*` 뿐이다 (링크 미리보기 3개와 구독 조회, 영수증은 Spring 이 먼저 받고 토스가 필요할 때만 501 로 PHP 에 넘긴다. 사진 올리기도 Spring 이 처리한다).

## 운영 띄우기 주의

- 운영은 반드시 `gradle bootJar` 로 만든 jar 를 `java -jar` 로 띄운다. `gradle bootRun`(로컬용)은 DevTools 가 켜져 오류 응답에 스택이 실린다.
- 띄우기 전에 `sh deploy/preflight.sh` 로 환경 변수를 점검한다 (운영은 `PROT_ENVIRONMENT=prod` 여야 한다. 아니면 인증번호 문자가 나가지 않고, DB 가 다른 서버에 있으면 기동이 거부된다).
- `prot.scheduler.trigger`(시험용 `/internal/scheduler/**`)는 운영 환경 변수에 넣지 않는다.
- nginx 서버 설정에 `server_tokens off;` 와 `recursive_error_pages on;` 이 있어야 한다. `/actuator`, `/internal` 은 Spring 으로 넘기지 않는다.
- **Spring 포트는 nginx 가 있는 같은 서버 안에서만 열린다.** 로그인, 인증번호, 업로드의 횟수 제한은 요청의 `X-Real-IP` 를 믿는데, nginx 가 이 값을 `$remote_addr` 로 덮어쓰기 때문에 안전하다. Spring 포트가 보안 그룹이나 방화벽으로 밖에 열려 있으면 요청자가 이 값을 바꿔 제한을 피할 수 있다. 같은 서버에서 jar 를 띄우면 `SERVER_ADDRESS=127.0.0.1` 로 묶는다 (컨테이너는 포트를 `127.0.0.1:8080:8080` 으로만 내보낸다).
- **nginx 서버 블록에 `client_max_body_size 64m;`** (Spring 의 multipart 한도와 같게)가 있어야 사진 올리기가 된다. 없으면 nginx 기본 1MB 에서 413 이 난다.

## 컨테이너와 systemd 로 띄우기

- 이미지: 저장소 루트에서 `docker build -t prot-spring .` (멀티 스테이지, JRE 21 alpine, 비루트 사용자 `prot`, 빌드 약 1분 30초). 실행은 `docker run --env-file <환경 파일> -p 127.0.0.1:8080:8080 prot-spring` (호스트 주소를 안 적으면 모든 주소로 열려 위 "같은 서버 안에서만" 이 깨진다). DB 가 서버의 `127.0.0.1` 에서만 받는 구성이면 기본(bridge) 컨테이너는 DB 에 닿지 못한다. 그때는 jar(systemd) + `SERVER_ADDRESS=127.0.0.1` 로 띄우거나 `--network host` 에 `SERVER_ADDRESS=127.0.0.1` 을 준다. 띄우기 전에 `ss -ltn` 으로 8080 을 다른 프로세스(개발 서버 Reverb 등)가 쓰지 않는지 보고, 겹치면 `SERVER_PORT`(컨테이너는 `-p` 의 호스트 쪽 번호)와 nginx `upstream` 의 포트를 같이 바꾼다. 환경 변수는 위 "운영 환경 변수"와 `sh deploy/preflight.sh` 가 보는 목록이다 (`JWT_SECRET`, `SPRING_DATASOURCE_URL/USERNAME/PASSWORD`, `PROT_ENVIRONMENT=prod` 등). 값은 이미지와 저장소에 넣지 않는다.
- 헬스체크는 이미지에 들어 있다 (`/actuator/health` 가 `UP`, 기동 60초 유예). `docker ps` 에 `healthy` 로 보인다.
- systemd: `deploy/prot-spring.service` 를 `/etc/systemd/system/` 에 두고, 환경 변수는 `EnvironmentFile=/etc/prot/spring.env` (권한 600)에 적는다. `java -jar` 로 띄운다 (`bootRun` 금지).
- 2026-12-28 시험(컨테이너, 로컬 MySQL):
  - `/api/centers` 200, 사용자 uid 100(`prot`).
  - 환경 변수 없이 띄우면 거부된다. 원격 DB 인데 `PROT_ENVIRONMENT` 가 prod 가 아니면 `EnvironmentGuard` 가 막고(`PROT_ALLOW_NONPROD=true` 가 있어야 시험 서버로 뜬다), `JWT_SECRET` 이 없으면 `Empty key` 로 기동이 실패한다 (종료 코드 1).

## 정상 종료와 롤링 교체

- `server.shutdown=graceful`, `spring.lifecycle.timeout-per-shutdown-phase=30s`. SIGTERM 을 받으면 새 연결을 받지 않고(연결 거절) 처리 중인 요청을 끝낸 뒤 종료한다. 시험: DB 테이블을 잠가 요청을 11초 붙들어 두고 SIGTERM 을 보냈더니 그 요청은 200 으로 끝났고, 컨테이너는 그 뒤에 종료 코드 143 으로 내려갔다. 종료 중 새 요청은 거절됐다 (nginx 가 다른 인스턴스나 PHP 로 돌린다).
- 오래 걸리는 종료를 기다려 주려면 `docker stop -t 60` 처럼 30초보다 길게 둔다 (systemd 예시는 `TimeoutStopSec=60`). 요청을 기다린 뒤 긴급 신고 문자 알림이 돌던 발송을 최대 15초(끊은 뒤 정리 5초) 더 기다리므로 30초 + 20초보다 길어야 한다. 이 값보다 짧으면 처리 중이던 요청이나 발송이 끊긴다.
- 정기 작업(`prot.scheduler.enabled=true`): 종료할 때 돌던 작업은 끝낼 때까지(최대 30초) 기다린 뒤 닫힌다. 시험: `lessons` 테이블을 잠가 `lessonReminders` 를 붙들어 둔 채 SIGTERM 을 보냈더니 작업이 잠금이 풀린 13초 뒤 끝난 다음에야 종료했고, 중간에 끊긴 작업은 없었다. 30초를 넘겨 강제 종료(SIGKILL)되면 도는 작업이 중간에 끊길 수 있다 (시험하지 않았다).
- 롤링 교체 중 두 인스턴스가 모두 `prot.scheduler.enabled=true` 여도 정기 작업은 한 대에서만 돈다. MySQL `GET_LOCK('prot-spring-scheduler')` 를 쥔 인스턴스가 리더다 (`SchedulerLeader`, 테이블이 필요 없다). 잠금을 못 잡은 쪽은 작업을 건너뛰고, 리더가 종료돼 잠금을 놓으면 다음 실행 시각에 이어받는다. 시험: 두 컨테이너를 동시에 켜 3분 동안 두었더니 12번 모두 리더 한 곳에서만 실행됐고 다른 쪽은 12번 모두 건너뛰었다. 리더를 내리고 새 인스턴스를 켜자 다음 분 정각에 이어받았다. 리더가 갑자기 죽으면 연결이 끊기는 즉시 잠금이 풀린다.
  - 따라서 운영 배포에서는 모든 인스턴스에 `PROT_SCHEDULER_ENABLED=true` 를 같게 두면 된다 (인스턴스마다 다르게 둘 필요 없음). PHP 스케줄러와는 그대로 같이 켜면 안 된다 (위 "스케줄러" 전환 계획대로 한쪽만).
  - 한계: 리더가 내려가고 다음 리더가 이어받는 사이(최대 한 번의 실행 시각)에는 그 시각의 작업이 한 번 건너뛰어질 수 있다. 중복 실행은 없다.
  - 로그로 보려면 `LOGGING_LEVEL_KR_CO_PROT_API_SCHEDULER=DEBUG` (실행/건너뜀이 줄마다 남는다).

## 기동 속도, 메모리, 권장 JAVA_OPTS

큰 데이터 DB(회원 5천, 수업 5만, 체크인 5만)에 컨테이너를 붙여 목록·대시보드·통계 52개 경로를 8개 스레드로 90초 동안 부른 결과 (오류 0건):

| 컨테이너 메모리 | 기동(health 200까지) | 유휴 메모리 | 부하 중 최대 | 요청 수 / 중앙값 / p95 |
|---|---|---|---|---|
| 256MiB | 3.3초 | 227MiB | 253MiB (한계에 거의 닿음) | 20,994건 / 20ms / 95ms |
| 512MiB | 3.5초 | 240MiB | 301MiB | 19,120건 / 21ms / 116ms |
| 1GiB | 4.9초 | 249MiB | 303MiB | 19,895건 / 21ms / 99ms |

- GC 뒤 살아 있는 힙은 약 40MB 뿐이고 힙은 90MB 안팎에서 움직인다. 메모리의 대부분(약 200MiB)은 힙 밖(메타스페이스, 스레드, 코드 캐시)이다. 그래서 컨테이너 메모리의 75% 를 힙 상한으로 두면(기본) 512MiB 에서는 힙 상한(384MB)과 힙 밖을 합쳐 한계를 넘길 수 있다.
- 권장: 컨테이너(또는 서버 할당) 메모리 **1GiB 이상**, `JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError -Duser.timezone=Asia/Seoul"` (Dockerfile 기본값, 1GiB 기준). 1GiB 이상이면 `MaxRAMPercentage=60` 까지 올려도 되지만 읽기 부하에서만 확인했다(사진 변환과 큰 본문 동시 요청은 확인하지 않음). 사진 라우트를 여는 서버는 50 을 유지한다. 256MiB 는 부하 중 한계에 닿아 권장하지 않는다. `ExitOnOutOfMemoryError` 는 메모리가 모자라면 반쯤 죽은 채 남지 않고 바로 내려가 재시작되게 한다 (`restart: on-failure` 나 systemd `Restart=on-failure`).
- **512MiB 컨테이너는 권장하지 않는다.** 위 표(읽기 부하)는 512MiB 에서도 통과했지만, 부하를 오래 준 뒤 8MB 본문 32개를 동시에 보내면 cgroup OOM 킬이 두 번 재현됐다(PR #47 재시험). 그래도 쓴다면 `MaxRAMPercentage=35~40` 으로 낮추고(한 번 시험: 최대 사용 393MB 에서 죽지 않음), 사진 라우트를 열면 `PROT_MEDIA_CONVERT_CONCURRENCY=1` 로 둔다 (아래 사진 올리기 메모리).
- **사진 올리기(경량본 변환) 메모리**: 변환은 JVM 힙 밖(libjpeg 계수, 이미지 버퍼)과 `cwebp` 프로세스를 따로 쓴다. 변환 하나는 JVM 이 300~390MiB 까지 오르고 `cwebp` 한 개는 약 60~165MiB 라, 동시 2개면 최대 약 600MiB 다. 그래서 사진을 올리는 라우트를 여는 인스턴스는 **컨테이너 메모리 1GiB** 로 하거나 `PROT_MEDIA_CONVERT_CONCURRENCY=1`(기본 2)로 낮춘다. systemd 로 띄우면 서비스에 `MemoryMax=` (JVM 힙 상한 + 약 400MiB 이상)를 걸어 `cwebp` 자식 프로세스까지 한 묶음으로 막는다. 1600만 화소를 넘는 그림과 큰 프로그레시브 JPEG 는 줄여 읽을 수 없어 경량본 없이 원본만 둔다.
- **동시 본문 예산 16MB**: JSON, form 본문은 메모리로 읽기 전에 `Content-Length` 만큼을 예산(`RequestNormalizeFilter.BUFFER_BUDGET`)에서 예약하고 요청이 끝나면 돌려준다. 예산이 모자라면 읽지 않고 503(`Retry-After`)을 준다. 그래서 nginx 의 `proxy_request_buffering on`(기본값)이 꺼지면 로그인 없이 느린 연결 20개로 JSON, form 요청이 약 60초 503 이 될 수 있다. **끄지 말 것** (`deploy/nginx/site-example.conf`). Spring 포트는 `127.0.0.1` 에만 바인딩해 nginx 밖에서 직접 닿지 않게 한다 (`SERVER_ADDRESS`).
- `-Duser.timezone=Asia/Seoul` 은 컨테이너(UTC)에서도 서울 시각으로 계산하게 한다. 다만 `JAVA_OPTS` 에 이 옵션이 빠져도(systemd 환경 파일 등) 안전하도록 `ProtApiApplication.main` 이 시작하자마자 JVM 기본 시간대를 서울로 고정하고 시작 로그에 "JVM 기본 시간대를 Asia/Seoul 로 고정함" 한 줄을 남긴다. 그래서 이 옵션은 있으면 좋은 이중 안전장치일 뿐 필수가 아니다. DB 쪽은 접속 주소의 `serverTimezone=Asia/Seoul` 이 맞춘다.

## 소셜 로그인 (Spring 전용 라우트, PHP 에 없다)
`POST /api/social/kakao`, `/api/social/apple`, `/api/social/kakao/link`, `/api/users/me/contact`. 표 `user_social_accounts` 가 필요하다 (PHP 마이그레이션이 들어오면 `contract/ci/regen-schema.sh` 로 `schema.sql` 을 다시 만든다).
입력은 인가 코드 {code, redirect_uri} (Apple 은 nonce, name 도). 서버가 공급자와 코드를 교환한다. 새 계정은 약관 동의가 필요해 첫 응답이 `{result:'agree_required', signup_ticket}` 이고, 앱이 `{signup_ticket, agrees:{age,terms,privacy}}` 를 다시 보낸다 (티켓은 10분, 서명됨).
환경 변수(값은 서버에만): `KAKAO_APP_ID`(있으면 토큰의 앱 ID 도 확인), `KAKAO_REST_API_KEY`, `KAKAO_CLIENT_SECRET`(있으면), `KAKAO_REDIRECT_URIS`(쉼표, 정확히 일치), `KAKAO_ADMIN_KEY`(있으면 탈퇴·연결 해제 때 카카오 연결 끊기, 없으면 건너뜀), `APPLE_CLIENT_ID`(Services ID), `APPLE_TEAM_ID`, `APPLE_KEY_ID`, `APPLE_PRIVATE_KEY`(p8 PEM, 개행은 `\n` 표기도 가능), `APPLE_REDIRECT_URIS`. 필수 값이 비면 그 로그인은 모두 거절한다. 시험용으로 `KAKAO_API_BASE`, `KAKAO_AUTH_BASE`, `APPLE_AUTH_BASE`, `APPLE_KEYS_URL` 로 주소를 바꿀 수 있다. 시험은 `SocialLoginTest`.
**확인된 이메일로 잇기**: 처음 온 공급자 id 라도 확인한 이메일(카카오 `is_email_valid`·`is_email_verified` 둘 다 참, Apple `email_verified`, 이메일 숨기기 주소는 제외)이 다른 방법으로 연결해 둔 회원의 것과 같으면 동의 화면 없이 그 회원에 잇고 `{result:'signed_in', auto_linked:true}` 를 준다. 후보가 둘 이상이거나(번호와 이메일이 다른 회원을 가리키는 경우 포함) 그 회원에 같은 공급자가 이미 연결돼 있으면 잇지 않는다. 정지 계정의 이메일이면 거절하고, 탈퇴 계정은 이메일만으로 복구 티켓을 주지 않는다. 이메일은 `user_social_accounts.email`(PHP 마이그레이션)에 연결과 함께 두고 연결을 지우면 같이 지워진다. 카카오는 콘솔의 이메일 동의항목이 켜져 있어야 이메일을 주고, 번호로만 가입한 회원은 이메일이 없어 이 방법으로 이어지지 않는다. 가입 티켓에 실리는 이메일은 `SOCIAL_TOKEN_KEY` 로 암호화하므로 키가 없으면 가입 때는 저장되지 않는다 (다음 로그인에 저장).
이어서: `POST /api/social/apple/link`(Apple 연결), `POST /api/social/restore {restore_ticket}`(탈퇴 7일 안 계정 복구, 소셜 로그인의 `result:'withdrawn'` 응답이 티켓을 준다), `POST /api/users/me/contact/merge {link_ticket}`(`/users/me/contact` 가 `link_required` 를 줄 때: 번호 인증을 마친 같은 번호의 정상 계정으로 소셜 연결을 옮기고, 지금 계정이 빈 새 계정일 때만 지운다). 가입 때 `agrees.marketing`(선택)은 번호 가입과 같이 `marketing_agreed_at` 과 `consent_records(MARKETING)` 로 남는다.
Apple 탈퇴 철회: `SOCIAL_TOKEN_KEY`(base64 32바이트)가 있으면 Apple 로그인 때 받은 refresh_token 을 AES-256-GCM 으로 암호화해 `user_social_accounts.provider_refresh_token` 에 두고, 회원 탈퇴(`DELETE /api/users`) 때 `{APPLE_AUTH_BASE}/auth/revoke` 로 철회한다 (실패해도 탈퇴는 성공, 토큰은 남음). 탈퇴한 계정으로 다시 Apple 로그인을 하면 새 토큰은 저장하지 않고 바로 철회한다. 키가 없으면 저장도 철회도 하지 않고 로그인은 그대로 된다. 키를 바꾸면 저장된 토큰은 복호화되지 않아 철회되지 않는다. 회원이 연결을 해제하면 남은 연결의 `email` 을 빈 글자로 바꿔 두어, 해제한 방법이 이메일로 다시 붙지 않는다.

### 트레이너 소셜 로그인, signup_ticket 연결
- 트레이너: `POST /api/trainer/social/kakao`, `/api/trainer/social/apple` (토큰 없이, 입력은 회원과 같다). `trainers.contact` 는 번호가 필요해 소셜만으로 계정을 만들지 않는다. 연결된 트레이너가 없거나 탈퇴한 상태면 `{result:'link_required', link_ticket}`(10분, 회원 가입 티켓과 용도가 달라 서로 바꿔 쓸 수 없다)을 주고, 앱은 번호 로그인(탈퇴 복구 포함)을 거친 뒤 `POST /api/trainer/social/link {link_ticket}` 으로 붙인다. 이후에는 그 소셜 계정만으로 `{result:'signed_in', trainer, token}`. 번호가 같다고 자동으로 붙이지 않는다. 다른 트레이너에 붙어 있어도 그 트레이너가 탈퇴하고 7일이 지났으면 옛 연결을 지우고 붙인다. 표 `trainer_social_accounts`(PHP 마이그레이션)가 필요하고 새 환경 변수는 없다 (카카오, Apple, `SOCIAL_TOKEN_KEY` 를 회원과 같이 쓴다).
- 회원과 트레이너는 같은 카카오 앱, 같은 Apple Services ID 를 쓴다. 한쪽이 탈퇴하거나 연결을 해제할 때 같은 공급자 id 가 다른 쪽 표에 **탈퇴하지 않은 계정**으로 남아 있으면 카카오 연결 끊기와 Apple 토큰 철회를 하지 않는다 (마지막으로 쓰는 쪽이 정리한다. `SocialRevoker`). 건너뛴 Apple 토큰은 다른 쪽 연결에 토큰이 없으면 넘겨 둔다. 탈퇴한 트레이너의 연결 행은 7일 복구를 위해 남고 개인정보 삭제(`WithdrawnAccountEraser`, PHP `Trainer::eraseOwnRecords`)가 지운다 (정지, 신고 확인 중이면 남긴다).
- 회원: `POST /api/social/{kakao|apple}/link` 도 `{signup_ticket}`(로그인 응답 `agree_required` 가 준 티켓)을 받는다 (코드 없이, 티켓의 공급자가 경로와 같아야 한다).

## PT 건강정보 (Laravel 암호화 호환)
`GET /api/health-consents`, `PATCH /api/pt-tickets/{id}/health-consent`, `GET /api/trainer/center-users/{id}/health-records`, `PUT /api/trainer/pt-tickets/{id}/health-record`, 정기 작업 `pt-health:purge`(매일 04:20, `ScheduledCommands.purgePtHealthRecords`). 표 `pt_health_records`, `pt_health_access_logs` 가 필요하다.
`pt_health_records` 의 세 칸(pain_parts, avoid_moves, intensity_notes)은 PHP 가 Laravel `encrypted` 캐스트로 `APP_KEY` 암호화(AES-256-CBC, base64 JSON {iv, value, mac, tag})해 저장한다. Spring 이 같은 값을 읽고 쓰려면 **같은 `APP_KEY` 를 Spring 서버에도 환경 변수로 둬야 한다** (`common/LaravelCrypt`, JDK 내장 암호만 쓴다). 값은 환경 변수로만 받고 로그, 응답, 예외 메시지에 남기지 않는다. 키를 Spring 서버에 두는 것은 결정이 필요한 일이므로 개발 서버에서 먼저 한다.
`APP_KEY` 가 없으면 이 4개 라우트는 DB 를 바꾸기 전에 501 을 내고 앞단이 PHP 로 되돌린다 (`deploy/nginx/fallback-501.txt`). 파기 작업은 값을 풀지 않으므로 키가 없어도 돈다. `APP_PREVIOUS_KEYS` 는 읽지 않는다 (키를 바꾸면 예전 값은 복호화되지 않아 500 이 된다).
로컬 비교: PHP 와 Spring 에 같은 `APP_KEY` 를 두고 `APP_KEY=... python3 contract/write_compare_fast.py "건강정보"` (환경 변수가 있으면 비교 도구가 암호문을 풀어 글자로 비교하고, 없으면 `<ENC>` 로 가린다). 시험은 `LaravelCryptTest`(PHP 가 만든 암호문 벡터), `PtHealthRecordsTest`.

## 이용요금 계약 조건
`GET/PUT/DELETE /api/admin/centers/{id}/contract`, `GET /api/owner/subscription/contract`, `POST /api/owner/subscription/contract/agreement`. 표 `center_contracts` 가 필요하다 (PHP 마이그레이션). 계약 조건 등록은 첫 결제 전 센터에 빌링 키가 남아 있으면 DB 를 바꾸기 전에 501 을 내고 앞단이 PHP 로 되돌린다 (`deploy/nginx/fallback-501.txt`).

## 탈퇴 회원 출석 분리 보관 (check-ins:purge-retained)
`accounts:erase-withdrawn` 이 탈퇴 회원의 출석을 지점마다 이름과 시각만 `check_in_retentions` 로 옮기고 원본을 지운다. 보관 기간이 지나면 `check-ins:purge-retained`(매일 05:30, `scheduler/CheckInRetention`)가 지운다. 표 `check_in_retentions`, `center_users.last_visited_on` 이 필요하다 (PHP 마이그레이션을 이 버전보다 먼저 배포한다). 보관 일수는 `CHECK_IN_RETENTION_DAYS`(비우면 365). PHP 에 값을 두었으면 Spring 에도 같게 둔다.

## 탈퇴 계정 개인정보 삭제 (accounts:erase-withdrawn)
`scheduler/WithdrawnAccountEraser` 가 매일 05:00(서울)에 탈퇴하고 7일이 지난 회원, 트레이너의 개인정보를 지운다 (PHP `EraseWithdrawnAccounts` + `ErasesPersonalInfo`). 대표 계정은 지우지 않는다. 스케줄러는 `PROT_SCHEDULER_ENABLED=true` 일 때만 돈다 (PHP 크론과 겹치지 않게 전환 때 하나만 켠다).
- 이름은 `알 수 없음`, 연락처는 비운다 (정지했거나 상대가 신고하고 관리자가 처리하지 않은 대화의 메시지가 있으면 연락처와 소셜 연결을 남긴다). 알림, 설정, 기기 토큰, 클라이언트 오류, 문의(사진 포함), 후기, 운동 기록, 요청 설명, 차단, PT 건강정보(동의는 철회로 남김), 직접 쓴 메시지(사진 포함)를 지우고 트레이너는 프로필, 자격증, 후기 답글도 지운다.
- 사진 파일은 PHP 처럼 원본(`{id}/{파일}`)과 만든 경량본(`{id}/conversions/{이름}-optimized.webp`)의 키를 직접 지운다 (`MediaStorage.delete`, 폴더 목록을 부르지 않아 `s3:DeleteObject` 만 있으면 된다). S3 의 DeleteObjects 가 키마다 돌려주는 오류(권한 등)를 확인해 하나라도 거부되면 실패로 본다. 지웠을 때만 media 행을 지우고, 못 지우면 행과 계정을 그대로 두고 다음 날 다시 한다 (한 계정이 실패해도 다음 계정으로 넘어간다). 행의 `disk`(경량본은 `conversions_disk`, 없으면 `disk`)가 이 서버의 `MEDIA_DISK` 와 다르면 그 저장소의 파일은 지울 수 없으니 지우지 않고 행도 남긴다 (PHP 는 행의 disk 로 그 저장소를 쓴다). 운영 전에 media 의 disk 값 분포(`select disk, conversions_disk, count(*) from media group by 1, 2`)를 확인한다.
- 다 지우면 탈퇴 사유는 익명 통계 `withdraw_stats`(월, 계정 종류, 사유, 개수)에만 남기고 계정에서는 지운다. 표 `withdraw_stats` 가 필요하다 (PHP 마이그레이션 `2027_01_07_100000`).
- 새 환경 변수는 없다. 로컬 비교: `MEDIA_ROOT`(PHP `storage/app/public`)를 Spring 의 `PROT_MEDIA_LOCAL_ROOT` 와 같게 두고 `python3 contract/scheduler_compare.py "탈퇴 계정 삭제"` (케이스의 `files` 는 시작 때 놓을 사진 파일, `readonly` 는 지우지 못하게 둘 폴더, `fails` 는 PHP, Spring 이 같이 실패해야 하는 케이스).

## 백업을 되살린 뒤: 지운 계정 다시 지우기

개인정보를 지운 계정의 종류, 번호, 시각은 DB 밖(`ERASURE_BUCKET`, 비우면 `PROT_ERASURE_ROOT` 폴더)에 남는다. DB 백업을 되살렸으면 정기 작업을 켜기 전에 손으로 돌린다. PHP 의 `accounts:reapply-erasures` 와 같은 목록이다.

```bash
java -jar app.jar --prot.erasures.run=list    # 되살아난 계정 수만 본다
java -jar app.jar --prot.erasures.run=apply   # 다시 지운다
```

서비스와 같은 환경 파일로 돌린다. 버킷 없이 폴더를 쓰면 `PROT_ERASURE_ROOT` 에 서비스와 같은 절대 경로를 준다(폴더가 없으면 실패한다).

`record` 는 이미 지운 계정을 DB 에서 읽어 목록을 채운다. 삭제 때 목록 저장이 실패했을 수 있으니 DB 를 되살리기 전에 돌리고, 종료 코드 0 을 확인한 뒤 되살린다. 결제 카드가 남은 대표는 실패로 세고 PHP 명령으로 지운다.
