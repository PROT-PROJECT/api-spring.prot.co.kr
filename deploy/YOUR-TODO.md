# 전환할 때 할 일 (순서대로)

값(주소, 키, 비밀번호)은 이 문서에 적지 않는다. 서버 명령은 사용자가 실행하고, 결과는 값을 가려 AI 에게 알려 준다. 자세한 절차는 `deploy/CUTOVER.md`. (2026-12-29, 열려 있던 PR 을 모두 병합한 상태 기준)

## 0. 지금 바로 (서버 없이)
1. 끝남: Spring 저장소가 있고 `dev` 브랜치 → PR 로 병합한다 (CI 는 `.github/workflows/ci.yml`).
2. PHP 저장소에 전달 (토스를 옮길 때, 출시 뒤): 토스 기본 URL 을 설정에서 읽게 하는 작은 PR.
3. PHP 저장소에 전달 (정기 작업을 Spring 으로 옮기기로 할 때만, 5번 장): PHP `Kernel` 에서 Spring 으로 옮긴 18개를 환경 변수로 끄는 변경. 지금 PHP 에는 이 스위치가 없다.

## 1. 운영 복사본으로 비교 (로컬)
4. 운영 DB 를 덤프해 저장소 밖 폴더에 둔다 (개인정보. 전환 전 수동 백업도 함께 받아 둔다. 현재 자동 백업이 없다).
5. `bash deploy/rehearsal.sh <덤프 경로> --cleanup` 을 실행한다. 읽기 3160건을 PHP 와 비교하고 값 없는 요약만 남긴다. 결과를 AI 에게 알린다.

## 2. 서버 준비 (앱 심사가 끝나고, 이용이 적은 시간)
6. Spring 을 띄울 곳과 크기를 정한다 (`deploy/README.md`). `java -jar` 로 띄운다 (`bootRun` 금지).
   - **컨테이너 메모리 1GiB 권장.** 사진 올리기가 경량본(WebP) 변환을 하며 변환 하나가 힙 수십 MB 와 `cwebp` 최대 약 170MB 를 쓴다. 512MiB 는 부하를 오래 준 뒤 8MB 본문 32개 동시에서 OOM 킬이 두 번 재현되어 권장하지 않는다. 그래도 쓰면 `JAVA_OPTS` 의 `MaxRAMPercentage` 를 35~40 으로 낮추고(한 번 시험) 사진 라우트를 열 때 `PROT_MEDIA_CONVERT_CONCURRENCY=1` (기본 2) 로 둔다 (`deploy/README.md`).
   - systemd 로 띄우면 서비스에 `MemoryMax=` 를 같은 크기로 둔다 (`cwebp` 같은 자식 프로세스도 이 한도에 들어간다).
7. **Spring 포트는 같은 서버 안(nginx)에서만 받게 한다.** 직접 실행, systemd 는 환경 변수 `SERVER_ADDRESS` 를 `127.0.0.1` 로 둔다. 컨테이너는 컨테이너 안이 아니라 바깥 쪽 주소를 막는다 (`-p 127.0.0.1:8080:8080` 꼴로 호스트 주소를 지정). 컨테이너 안에서 `SERVER_ADDRESS` 를 바꾸면 밖에서 닿지 않는다.
8. **서버에 `cwebp` 를 설치한다** (배포판 패키지 이름은 `libwebp-tools` 또는 `webp`). 컨테이너 이미지(`Dockerfile`)에는 이미 들어 있다. 없으면 사진 경량본이 만들어지지 않고 원본만 나간다 (`preflight.sh` 가 경고한다). 실행 파일이 PATH 에 없으면 `PROT_MEDIA_CWEBP` 에 경로를 준다.
9. 환경 변수를 PHP `.env` 와 같은 값으로 넣는다 (이름만 적는다):
   - 필수: `PROT_ENVIRONMENT=prod`, `JWT_SECRET`(PHP 와 같아야 로그인이 이어진다), DB 접속, `NCP_*`(문자), `FIREBASE_CREDENTIALS`, `REVERB_*`, `APP_CLIENT_URL`, `TOSS_BILLING_SECRET_KEY`. 스토어 심사용 번호가 있으면 `REVIEW_CONTACTS`, `REVIEW_CODE`(선택, 둘 다 있어야 쓴다).
   - 관리자 비밀번호 찾기 메일(필수): `MAIL_HOST`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS`, `APP_NAME` (안 넣으면 제목이 [Laravel] 로 나간다). 선택: `MAIL_PORT`(기본 587), `MAIL_FROM_NAME`. 암호화는 `MAIL_ENCRYPTION` 이 아니라 포트로 정한다 (465 면 SSL).
   - 사업자 확인, 휴일 동기화(필수): `NTS_SERVICE_KEY`.
   - 사진 올리기(필수): `AWS_BUCKET`, `PROT_MEDIA_BASE_URL`(이미지 주소의 앞부분, PHP 와 같은 S3/CDN 주소). 선택: `AWS_DEFAULT_REGION`, 별도 S3 호환 주소를 쓰면 `AWS_ENDPOINT`(경로 방식이면 `AWS_USE_PATH_STYLE_ENDPOINT`), 키는 서버 IAM 역할로 받으면 `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` 를 생략한다. `MEDIA_DISK` 는 PHP `.env` 와 같은 값(기본 `s3`). `PROT_MEDIA_STORAGE` 는 운영에서 넣지 않는다(비우면 s3). `PROT_MEDIA_CONVERT_CONCURRENCY`(기본 2), 버킷이 ACL 을 막으면 `PROT_MEDIA_S3_ACL` 을 비운다.
   - PT 건강정보(선택): `APP_KEY` (**PHP 와 같은 값**, 있어야 건강정보 4개 라우트를 Spring 이 처리한다. 없으면 그 4개는 PHP 로 넘어간다. 아래 결정 1).
   - 소셜 로그인(앱에서 쓸 때): `KAKAO_*`, `APPLE_*`, `SOCIAL_TOKEN_KEY`. 없으면 해당 로그인만 거절한다.
   - `PROT_SCHEDULER_ENABLED` 는 넣지 않는다 (정기 작업은 PHP 크론이 계속. 옮길 때의 순서는 5번 장).
10. **S3 권한** (Spring 이 쓰는 IAM 역할이나 키): 그 버킷에 `s3:PutObject`, `s3:DeleteObject`. 기본 ACL 이 `public-read`(PHP 의 public 과 같다)라 `s3:PutObjectAcl` 도 필요하다 (버킷이 ACL 을 막으면 `PROT_MEDIA_S3_ACL` 을 비우고 이 권한은 뺀다). `s3:ListBucket` 은 올리다가 되돌려졌을 때 남은 파일을 치우는 데에만 쓴다 (없어도 올리기와 지우기는 되고, 가끔 고아 파일이 남아 로그에 오류가 찍힌다). `s3:GetObject` 는 쓰지 않는다 (읽기는 공개 주소가 한다).
11. **서버 DB 에서 한 번 확인한다** (읽기만):
    `select disk, conversions_disk, count(*) from media group by 1, 2;`
    값이 `MEDIA_DISK`(보통 `s3`) 한 가지로만 나오면 된다. 다른 값이 섞이면 결과(값 없이 종류와 개수)를 AI 에게 알린다. Spring 은 행의 disk 가 자기 `MEDIA_DISK` 와 다르면 그 파일을 지우지 않고 행도 남긴다.
12. `sh deploy/preflight.sh` 가 필수를 모두 "있음" 으로 보여 주는지 확인한다 (선택 항목은 따로 표시되고, `cwebp` 와 `PROT_MEDIA_STORAGE` 경고가 없어야 한다).
13. nginx 에 `deploy/nginx` 파일을 놓고 서버 블록에 `server_tokens off;`, `recursive_error_pages on;`, **`client_max_body_size 64m;`** 를 넣는다 (사진 올리기. 사진 한 장은 10MB 까지, 요청 전체는 Spring 한도와 같은 64MB). `proxy_request_buffering` 은 기본값(on) 그대로 둔다(끄면 로그인 없이 느린 연결 20개로 JSON, form 요청이 약 60초 503 이 될 수 있다, `deploy/README.md`). `nginx -t` 후 reload (이때는 아직 전부 PHP).
14. Spring 을 시작하고 서버 안에서 `/actuator/health` 가 UP, `/api/centers` 가 200 인지 본다.

## 3. 확인 (같이)
15. 운영과 같은 키로 푸시를 한 건 실제로 보내 본다 (Spring 의 FCM 은 가짜 서버로만 시험됨).
16. 채팅 13개와 토스 구독 카드·결제, 토스 키 저장·삭제는 PHP 에 남으므로 영향 없음을 확인한다.
17. 사진 올리기 한 건을 직접 해 본다 (예: 대표 센터 사진). 올린 뒤 S3 에 원본과 `conversions` 아래 경량본이 생기고 `media` 행의 `disk`, `conversions_disk` 가 `MEDIA_DISK` 와 같은지 본다.

## 4. 켜기 (읽기 → 쓰기, 한 그룹씩)
18. `prot-switch-cutover.conf` 의 줄을 R1(관리자 읽기) → R2(대표) → R3(트레이너) → R4(회원) 순으로 하나씩 지우고 reload 한다. 각 단계 뒤 CUTOVER.md 의 지표(오류율, 응답 시간, 로그인)를 본다. 그룹별 라우트 수와 Spring 전용 경로는 `python3 deploy/nginx/groups.py`.
19. 읽기가 하루 이상 문제없으면 쓰기 W1 → W4, 마지막에 W5(로그인·가입, 소셜 로그인, 관리자 비밀번호 찾기)를 켠다. 소셜 로그인과 연락처 연결을 쓰는 새 앱은 W4, W5 가 켜진 뒤에 낸다 (PHP 에는 그 경로가 없다). 웹이 모든 쓰기를 multipart 로 보내는 처리는 구현·시험을 마쳤다.
20. 문제 때 되돌리기: 줄을 다시 넣고 reload (또는 `prot-switch.conf`). 로그인은 같은 `JWT_SECRET` 이라 풀리지 않는다.

## 5. 정기 작업 (기본: 그대로 PHP 크론, 옮기려면 이 순서)
기본은 지금 그대로다. PHP 크론이 22개를 모두 돌리고 Spring 은 `PROT_SCHEDULER_ENABLED` 를 두지 않는다 (중복도 공백도 없다). Spring 에 18개가 있고 토스 4개(구독 청구 등)는 PHP 에만 있어서 **PHP 크론 전체를 끌 수는 없다.** 18개를 Spring 으로 옮기기로 하면 이 순서로 한다:
21. PHP `main` 에 `withdraw_stats` 표를 만드는 마이그레이션(`2027_01_07_100000`)이 배포돼 있어야 한다 (지금은 PHP `dev` 에만 있다). 서버 DB 에서 `show tables like 'withdraw_stats';` 가 한 줄 나오는지 본다. 없으면 켜지 않는다 (탈퇴 계정 삭제 작업이 계정마다 실패한다).
22. 0번 장 3번의 PHP 변경(옮긴 18개를 환경 변수로 끄는 스위치)을 `main` 에 배포한다. 배포만으로는 아무것도 바뀌지 않아야 한다 (스위치 기본값은 "모두 돈다").
23. PHP `.env` 에서 옮긴 18개를 끄고, 바로 이어서 Spring 환경에 `PROT_SCHEDULER_ENABLED=true` 를 넣고 다시 시작한다 (모든 인스턴스를 같게. 한 대만 리더로 돈다). 두 곳이 같은 작업을 동시에 돌리면 알림이 두 번 가므로 두 단계 사이를 짧게 한다.
24. 몇 분 동안 Spring 로그에 "정기 작업 실행" 이 한 분에 한 번씩인지, PHP 로그에 옮긴 작업이 안 도는지 본다. 토스 4개는 PHP 에서 계속 도는지도 본다.
25. 되돌리기는 반대 순서다 (Spring 의 `PROT_SCHEDULER_ENABLED` 를 빼고 다시 시작 → PHP `.env` 의 스위치를 다시 켠다).

## 6. 정할 것
사용자가 정해 주세요 (기본값으로 진행 중):
1. **`APP_KEY` 를 Spring 서버에 둘지.** 두면 PT 건강정보 4개 라우트를 Spring 이 처리하고(나중에 토스 키 암호화에도 필요), 안 두면 그 4개는 PHP 로 넘어간다. 키가 한 곳 더 있게 되는 것이 단점이다. (기본: 두지 않고 PHP 로 넘김)
2. **트레이너 탈퇴 사유 통계가 빈 값으로 쌓이는 PHP 동작을 고칠지.** PHP 는 트레이너의 탈퇴 사유를 먼저 지운 뒤 통계(`withdraw_stats`)에 세서 트레이너 쪽 사유 칸이 늘 빈 글자다. Spring 은 PHP 와 같게 옮겼다. 고치려면 PHP 와 Spring 을 같이 바꾼다. (기본: 그대로)
3. **채팅을 어떻게 옮길지.** 채팅 13개 가운데 읽음·신고 4개를 먼저 옮기고 나머지(대화 열기, 메시지 보내기, 접속 인증)를 나중에 할지, 13개를 한꺼번에 옮길지. (기본: 출시 뒤, 나중에 정함)
4. **느린 연결 방어를 nginx 에만 맡길지, 코드에도 넣을지.** 지금은 nginx 가 본문을 다 받은 뒤 Spring 에 넘기는 기본 동작(`proxy_request_buffering on`)과 Spring 포트 127.0.0.1 바인딩에 맡긴다. 코드에도 넣는 일은 약 1시간과 재시험이 든다. (선택, 기본: nginx 에만 맡김)

정해진 것:
- 요청 횟수 제한(로그인 5회/5분, 인증번호, 전체 분당 500)은 서버 메모리에 둔다 (2026-12-28, Redis 는 붙이지 않는다). 재시작하면 초기화되고 PHP 와 합쳐지지 않는다.
- 토스 키 저장·삭제는 Spring 으로 옮기는 목록에서 뺀다 (PHP 에 둔다).
- 앱 심사 중에는 `main` 에 올리지 않는다. 운영 전환 날짜는 사용자가 정한다.
