# nginx 로 PHP 와 Spring 나누기

Spring 은 GET 만 처리한다. nginx 가 GET, HEAD 이면서 옮긴 경로면 Spring 으로, 나머지(쓰기, 로그인, 결제, 옮기지 않은 읽기)는 모두 PHP 로 보낸다.

| 파일 | 내용 |
|---|---|
| `nginx/gen.py` | `auth/*Routes.java` 에서 경로 지도 `prot-routes.conf` 를 만든다. 경로를 옮기면 다시 돌린다 |
| `nginx/prot-routes.conf` | 자동 생성. 직접 고치지 않는다 |
| `nginx/prot-switch.conf` | 되돌리기 스위치. 한 줄 더하고 `nginx -s reload` 하면 그 경로가 PHP 로 돌아간다 |
| `nginx/site-example.conf` | 기존 server 블록에 더할 부분 (예시, 운영 nginx 에서는 시험하지 않았다) |
| `nginx/check.py` | PHP 의 GET 경로 전체와 지도를 맞춰 본다 |
| `nginx/test-local.conf` | 로컬 docker 시험용 |

## 경로를 옮길 때

1. `python3 deploy/nginx/gen.py > deploy/nginx/prot-routes.conf`
2. `php artisan route:list --json --path=api > routes.json` 후 `python3 deploy/nginx/check.py routes.json` (오류 없이 끝나야 한다)

## 되돌리기

- 경로 하나: `prot-switch.conf` 의 map 안에 `~^/api/admin/payments 1;` 처럼 적고 reload
- 전부: `~^/ 1;` 한 줄 (Spring 을 거치지 않고 모두 PHP)
- Spring 이 죽으면(502, 503, 504) 예시 설정이 PHP 로 보낸다. 404 나 500 은 되돌리지 않는다

## 로컬 시험

```
docker run -d --name prot-nginx-test -p 8300:8300 \
  -v "$PWD/deploy/nginx/test-local.conf:/etc/nginx/nginx.conf:ro" \
  -v "$PWD/deploy/nginx:/etc/nginx/prot:ro" nginx:alpine
python3 contract/compare.py http://localhost:8199 http://localhost:8300
```

2026-12-23 결과: 3038건 중 3032건 같음 (나머지 6건은 로컬 PHP 에 PR #6, #7 이 없는 차이). 되돌리기 스위치도 확인했다.

## 알아 둘 것

- nginx 는 설정 값 하나가 4096 자를 넘으면 읽지 못해 정규식을 여러 줄로 나눴다.
- 옮기지 않은 GET: `/api/lessons/*/link-preview`, `/api/trainer/link-previews`, `/api/owner/lessons/*/link-preview`, `/api/owner/subscription`, `/api/owner/payments/*/receipt`, `/log-viewer/*`.
