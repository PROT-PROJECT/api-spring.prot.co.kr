# PROT API (Spring Boot)

헬스장 회원앱, 트레이너앱, 대표·관리자 웹이 쓰는 서버 API. 기존 PHP(Laravel) 서버 `api.prot.co.kr` 를 Spring Boot(Java 21)로 옮긴 것이다.

## PHP 와의 관계

- **한 번에 바꾸지 않고 라우트(메서드 + 경로) 단위로 옮긴다 (strangler).** 앞단 nginx 가 (메서드, 경로)마다 Spring 과 PHP 를 고른다. 지도는 컨트롤러 매핑에서 `deploy/nginx/gen.py` 로 만든다.
- 두 서버가 **같은 MySQL, 같은 스키마**를 쓴다. 스키마 변경은 전환이 끝날 때까지 PHP 의 Laravel 마이그레이션 한 곳에서만 한다. Spring 은 DB 를 바꾸는 마이그레이션을 갖지 않는다.
- 로그인 토큰(JWT)과 블랙리스트도 같은 형식, 같은 테이블이다.
- **PHP 가 기준이다.** 응답 필드, 순서, 메시지 문구, 페이지 링크, DB 변화가 PHP 와 같을 때만 그 경로를 연다. 아직 옮기지 못한 것(실시간 채팅, 토스 구독 카드·결제와 토스 키 저장·삭제, 정기 작업 4개)은 PHP 가 계속 처리한다 (`deploy/POST-RELEASE.md`).
- 문제가 생기면 nginx 그룹 단위로 한 줄에 PHP 로 되돌린다 (`deploy/CUTOVER.md`).

## 로컬 실행

필요한 것: JDK 21, Docker, Python 3. 비교 시험에는 PHP 저장소(`api.prot.co.kr`)와 PHP 8.5 가 필요하다.

```bash
docker compose up -d                # MySQL 8
JWT_SECRET=<32자 이상 임의 문자열> ./gradlew bootRun
```

환경 변수 이름과 의미는 `src/main/resources/application.yaml` 과 `deploy/preflight.sh` 에 있다. 값(비밀번호, 키, 서버 주소)은 저장소에 두지 않는다.

## 시험

```bash
JWT_SECRET=<32자 이상 임의 문자열> ./gradlew test   # 단위, 부팅 시험
python3 contract/schema_check.py                     # Spring 의 SQL 이 쓰는 테이블, 열이 스키마에 있는지
```

CI 는 같은 두 가지를 돌리고 `bootJar` 가 만들어지는지 확인한다 (`.github/workflows/ci.yml`).

## PHP 와 비교하는 도구 (`contract/`)

같은 DB 를 보는 PHP 와 Spring 을 띄워 놓고 응답과 DB 변화를 비교한다. 자세한 환경 변수와 사용법은 `DEVELOPMENT.md` 와 각 파일 머리말에 있다.

| 도구 | 용도 |
|---|---|
| `compare.py` | 읽기(GET) 응답 비교. `cases.json` 의 경로와 `contract/web` 의 웹 호출 모양 |
| `write_compare.py` | 쓰기 비교. 같은 시작 DB 에서 PHP 한 번, Spring 한 번 돌려 응답과 DB 변화를 비교. `write-cases*.json`, `MODE=multipart` 로 웹의 FormData 모양도 시험 |
| `scheduler_compare.py` | 정기 작업(artisan 명령 대 Spring 작업) 비교 |
| `success_check.py` | 쓰기 라우트마다 PHP 가 2xx 로 끝내는 케이스가 있는지 점검 (케이스의 토큰, 본문 실수나 DB 시드 차이로 모든 케이스가 4xx 라 "같음" 이 비어 있는 곳 찾기) |
| `blacklist.py`, `race.py`, `latency.py` | JWT 로그아웃 상호 인식, 동시 요청 경합, 응답 시간 |
| `race_admin_access.py` | 원문 열람 추가 승인(Spring 전용)의 동시 신청, 승인·거절, 종결·재배정 중 열람 경합 (PHP 비교 없음) |
| `schema_check.py`, `ci/regen-schema.sh` | SQL 스키마 검사, CI 용 스키마 다시 만들기 |
| `auth_matrix.py`, `idor_matrix.py`, `edge_matrix.py`, `sqli_probe.py` | 권한, 남의 자료 접근, 경계값, SQL 주입 점검 |

경로를 옮기는 순서: 컨트롤러 작성 → `cases.json` 또는 `write-cases-*.json` 에 케이스 추가 → 비교가 모두 같음 → `deploy/nginx/gen.py` 로 지도 갱신 → `deploy/nginx/check.py --strict-cases`.

## 문서 목차

| 문서 | 내용 |
|---|---|
| `MIGRATION-STATUS.md` | 옮긴 것, 안 옮긴 것, 결정 대기 항목 |
| `DEVELOPMENT.md` | 개발 메모: 구조, 경로 옮기는 법, 쓰기 경로 규칙 |
| `deploy/README.md` | nginx 지도(`gen.py`, `php-only.txt`, `fallback-501.txt`) 사용법 |
| `deploy/CUTOVER.md` | 서버 전환 절차, 되돌리기, 정기 작업 처리 방침 |
| `deploy/POST-RELEASE.md` | 출시 뒤 옮길 것(토스, 채팅, 미디어, 정기 작업)의 설계 |
| `deploy/YOUR-TODO.md` | 사람이 해야 하는 일 |
| `deploy/rehearsal.sh` | 운영 덤프로 전환 리허설(비교 시험)을 하는 스크립트 |
| `contract/` | 위 비교, 점검 도구와 케이스 |

## 작업 규칙

`CLAUDE.md` 에 있다 (브랜치, PR, 커밋 형식, AI 의 머지 금지).
