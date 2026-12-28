# 전환할 때 할 일 (순서대로)

값(주소, 키, 비밀번호)은 이 문서에 적지 않는다. 서버 명령은 사용자가 실행하고, 결과는 값을 가려 AI 에게 알려 준다. 자세한 절차는 `deploy/CUTOVER.md`.

## 0. 지금 바로 (서버 없이)
1. Spring 저장소 만들기를 승인한다 (예: PROT-PROJECT/api-spring.prot.co.kr, 비공개로 시작). 승인하면 AI 가 `dev` 에서 브랜치 → PR 로 올린다 (CI 는 `.github/workflows/ci.yml`).
2. PHP 저장소에 전달: 토스 기본 URL 을 설정에서 읽게 하는 작은 PR (토스를 옮길 때 필요).

## 1. 운영 복사본으로 비교 (로컬)
3. 운영 DB 를 덤프해 저장소 밖 폴더에 둔다 (개인정보. 전환 전 수동 백업도 함께 받아 둔다. 현재 자동 백업이 없다).
4. `bash deploy/rehearsal.sh <덤프 경로> --cleanup` 을 실행한다. 읽기 3160건을 PHP 와 비교하고 값 없는 요약만 남긴다. 결과를 AI 에게 알린다.

## 2. 서버 준비 (앱 심사가 끝나고, 이용이 적은 시간)
5. Spring 을 띄울 곳을 정한다 (컨테이너 512MiB 이상 또는 systemd, `deploy/README.md`). `java -jar` 로 띄운다 (`bootRun` 금지).
6. 환경 변수를 PHP `.env` 와 같은 값으로 넣는다: `PROT_ENVIRONMENT=prod`, `JWT_SECRET`(PHP 와 같아야 로그인이 이어진다), DB 접속, `NCP_*`(문자), `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_ENCRYPTION`, `MAIL_FROM_ADDRESS`, `MAIL_FROM_NAME`, `APP_NAME`(관리자 비밀번호 찾기 메일, 안 넣으면 제목이 [Laravel] 로 나간다), `FIREBASE_CREDENTIALS`, `REVERB_*`, `APP_CLIENT_URL`, `NTS_SERVICE_KEY`, `TOSS_BILLING_SECRET_KEY`, `REVIEW_*`. `PROT_SCHEDULER_ENABLED` 는 넣지 않는다(정기 작업은 PHP 크론이 계속).
7. `sh deploy/preflight.sh` 가 모두 "있음" 인지 확인한다.
8. nginx 에 `deploy/nginx` 파일을 놓고 서버 블록에 `server_tokens off;` 와 `recursive_error_pages on;` 을 넣는다. `nginx -t` 후 reload (이때는 아직 전부 PHP).
9. Spring 을 시작하고 서버 안에서 `/actuator/health` 가 UP, `/api/centers` 가 200 인지 본다.

## 3. 확인 (같이)
10. 운영과 같은 키로 푸시를 한 건 실제로 보내 본다 (Spring 의 FCM 은 가짜 서버로만 시험됨).
11. 채팅은 PHP 에 남으므로 영향 없음을 확인한다.

## 4. 켜기 (읽기 → 쓰기, 한 그룹씩)
12. `prot-switch-cutover.conf` 의 줄을 R1(관리자 읽기) → R2(대표) → R3(트레이너) → R4(회원) 순으로 하나씩 지우고 reload 한다. 각 단계 뒤 CUTOVER.md 의 지표(오류율, 응답 시간, 로그인)를 본다.
13. 읽기가 하루 이상 문제없으면 쓰기 W1 → W4, 마지막에 W5(로그인·가입)를 켠다. 웹이 모든 쓰기를 multipart 로 보내는 처리는 구현·시험을 마쳤다.
14. 문제 때 되돌리기: 줄을 다시 넣고 reload (또는 `prot-switch.conf`). 로그인은 같은 `JWT_SECRET` 이라 풀리지 않는다.

## 5. 정할 것 (기본값으로 진행 중)
- 요청 횟수 제한(로그인 5회/5분, 인증번호, 전체 분당 500)은 Spring 메모리라 재시작하면 초기화되고 PHP 와 합쳐지지 않는다. DB/Redis 로 옮길지 (기본: 그대로).
- 앱 심사 중에는 `main` 에 올리지 않는다. 운영 전환 날짜를 정한다.
