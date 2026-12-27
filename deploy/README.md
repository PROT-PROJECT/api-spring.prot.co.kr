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
| `nginx/test-local.conf` | 로컬 docker 시험용 |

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

Spring 이 인증번호를 문자로 보내려면 `PROT_ENVIRONMENT=prod`(이 값이 아니면 인증번호가 123456 고정이다. 운영에서 빠뜨리면 아무 번호나 로그인된다), `NCP_ACCESS_KEY`, `NCP_SECRET_KEY`, `NCP_SENS_SERVICE_ID`, `NCP_SENS_FROM`, 심사용 `REVIEW_CONTACTS`, `REVIEW_CODE`, 토큰용 `JWT_SECRET`, `JWT_TTL` 이 PHP 와 같은 값이어야 한다. 문자 호출은 `contract/fake_sens.py` 가짜 서버(`PROT_SMS_BASE_URL`)로 시험했다.

## 알아 둘 것

- nginx 는 설정 값 하나가 4096 자를 넘으면 읽지 못해 정규식을 여러 줄로 나눴다.
- 옮기지 않은 GET: `/api/lessons/*/link-preview`, `/api/trainer/link-previews`, `/api/owner/lessons/*/link-preview`, `/api/owner/subscription`, `/api/owner/payments/*/receipt`, `/log-viewer/*`.

## 운영 띄우기 주의

- 운영은 반드시 `gradle bootJar` 로 만든 jar 를 `java -jar` 로 띄운다. `gradle bootRun`(로컬용)은 DevTools 가 켜져 오류 응답에 스택이 실린다.
- 띄우기 전에 `sh deploy/preflight.sh` 로 환경 변수를 점검한다 (`PROT_ENVIRONMENT=prod` 가 아니면 인증번호가 123456 으로 고정되어 기동이 거부된다).
- `prot.scheduler.trigger`(시험용 `/internal/scheduler/**`)는 운영 환경 변수에 넣지 않는다.
- nginx 서버 설정에 `server_tokens off;` 와 `recursive_error_pages on;` 이 있어야 한다. `/actuator`, `/internal` 은 Spring 으로 넘기지 않는다.
