# PROT API (Spring Boot)

PHP(Laravel) 서버 `api.prot.co.kr` 를 라우트 단위로 옮기는 Spring Boot 서버. 개요는 `README.md`.

## Git, PR (PHP 저장소와 같은 규칙)

- 작업 전에 `git fetch` 하고 `origin/dev` 에서 새 브랜치를 만든다. 항상 브랜치 → PR(base `dev`)로만 올린다.
- **`dev`, `main` 에 직접 push 하지 않는다.** `main` 으로는 `dev` 에서 온 PR 만 허용한다 (CI 의 Gate). `dev` 를 `main` 으로 올리는 것도 사용자가 말했을 때만 한다.
- **AI 는 PR 을 머지하지 않는다.** 방법을 가리지 않고 금지다. 머지는 사람이 GitHub 화면에서 누른다. CI(`Gate`, `Test`, `API`)를 통과하지 못한 PR 은 머지하지 않는다.
- 커밋 메시지는 `feat: 한 일을 한국어로`. 자기 파일만 골라 커밋하고, 태그 없는 `git stash` 는 쓰지 않는다.
- `.env`, 키, 비밀번호, 서버 주소는 커밋, 출력, PR 본문에 적지 않는다.

## 옮길 때

- **PHP 가 기준이다.** 응답, 메시지, 정렬, DB 변화가 PHP 와 같아야 한다. 같음을 `contract/compare.py`, `write_compare.py` 로 확인한 경로만 nginx 지도에서 연다 (`deploy/nginx/gen.py` 다시 실행, `check.py --strict-cases` 통과).
- 스키마는 PHP 의 Laravel 마이그레이션에서만 바꾼다. Spring 은 바꾸지 않는다. SQL 이 쓰는 열은 `contract/schema_check.py` 가 검사한다.
- PHP 가 하는 입력 처리(공백 다듬기, 빈 문자열 → null, 줄바꿈, `_method`, multipart)는 `RequestNormalizeFilter`, `common/Rules` 가 같게 한다. 새 검증은 `Rules` 를 쓴다.
- 돈, 환불, 알림처럼 되돌리기 어려운 일은 한 번만 실행되게 하고(트랜잭션, 잠금), 바꾸기 전에 501 로 PHP 에 넘기는 경우는 `deploy/nginx/fallback-501.txt` 에 적는다.
- 로그, 응답에 토큰, 비밀번호, 개인정보를 남기지 않는다 (`SafeLog`).

## 로컬 실행, 시험

- JDK 21, Docker(MySQL), Python 3. `docker compose up -d` 후 `JWT_SECRET=<임의 32자 이상> ./gradlew bootRun`.
- 시험: `JWT_SECRET=<임의 32자 이상> ./gradlew test`, `python3 contract/schema_check.py`.
- PHP 와 비교: `README.md` 의 도구 표와 `DEVELOPMENT.md`. 여러 세션이 쓰는 DB, 포트는 서로 다르니 자기 것만 쓴다.
- 프로세스를 끌 때 `pkill -f` 는 쓰지 않는다. 자기가 띄운 것의 PID 로만 끈다.
- 서버 전환, 되돌리기는 `deploy/CUTOVER.md`, 출시 뒤 할 일은 `deploy/POST-RELEASE.md`.
