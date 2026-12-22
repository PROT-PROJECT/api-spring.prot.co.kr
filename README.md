# PROT API (Spring Boot)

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
| GET /api/centers | 완료 (로그인 시 위치 이용 기록은 인증을 옮길 때 같이) |
| GET /api/centers/{id} | 완료 (로그인 시 비콘 필드는 인증을 옮길 때 같이) |

## 구조

- `common/` Laravel 과 같은 검증 메시지(`Rules`, `Josa`), 422·404 응답, 페이지네이션(`Paginator`)
- `center/` 센터 목록·자세히보기
- 응답은 `Map` 으로 만든다 (필드 순서와 생략 규칙을 PHP Resource 와 똑같이 맞추기 위해)
