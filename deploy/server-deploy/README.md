# 서버 자동 배포 (개발 서버 / 운영 서버)

PHP 저장소의 `deploy/server-deploy.sh` 와 같은 방식이다. 서버의 cron 이 2분마다 `run.sh` 를 돌려, 브랜치에 새 커밋이 있으면 jar 를 만들어 systemd 로 띄운다. GitHub 러너는 두지 않는다.
- `dev` 브랜치는 바로 배포, `main` 은 그 커밋의 CI 필수 검사(`Gate`, `API`)가 성공해야 배포.
- 새 릴리스가 `/actuator/health` 에서 UP 이 되지 않으면 자동으로 이전 릴리스로 되돌린다.
- 이 배포는 Spring 을 띄워만 둔다. nginx 지도(`deploy/nginx`)를 켜기 전에는 트래픽이 오지 않는다.

값(주소, 키, 비밀번호)은 이 저장소에 적지 않는다. 서버의 환경 파일에만 둔다.

**개발 서버 주의 두 가지.** (1) 8080 은 개발 서버의 Reverb 가 쓴다. Spring 은 8090 으로 띄운다: 환경 파일에 `SERVER_PORT=8090`, 이 스크립트에는 `PORT=8090` (아래 cron 줄), nginx upstream 도 8090 (`deploy/nginx/site-example.conf`). (2) 서버에 이미 있는 `~/prot-deploy/` 는 웹·PHP 자동 배포 폴더다. 이 스크립트는 `~/prot-spring-deploy/` 에 둔다 (같은 폴더에 복사하면 그쪽 `run.sh` 를 덮어써 자동 배포가 멈춘다).

## 1. 서버 준비 (한 번만, 사용자가 서버에서)

1. **JDK 21 또는 Docker** 중 하나. JDK 21 이 있으면 `gradle` 로, 없고 Docker 가 있으면 저장소의 `Dockerfile` 빌드 단계로 jar 를 만든다 (`BUILD=gradle|docker` 로 고정 가능). 메모리는 빌드에 1GB 이상 여유가 필요하다.
2. 실행 사용자 `prot` 만들기: `sudo useradd --system --home /opt/prot-spring --shell /usr/sbin/nologin prot`
3. 폴더: `sudo mkdir -p /opt/prot-spring/releases /etc/prot && sudo chown -R <배포 사용자>:prot /opt/prot-spring && sudo chmod 750 /opt/prot-spring` (배포 사용자는 cron 을 돌리는 ubuntu 같은 계정, `prot` 은 jar 를 읽기만 한다)
4. **환경 파일** `/etc/prot/spring.env` (권한 600, 소유자 root). `NAME=value` 한 줄씩. 필요한 변수는 `deploy/README.md` 의 "운영 환경 변수" 와 `deploy/preflight.sh` 목록이다. 개발 서버는 `PROT_ENVIRONMENT=dev` 와 `PROT_ALLOW_NONPROD=true` 를 넣는다 (`dev` 는 인증번호 123456 고정을 켜므로 개발 서버에서만. 값을 안 넣으면 번호를 새로 만들지만 문자가 나가지 않아 휴대폰 인증을 끝낼 수 없다).
5. systemd: `sudo cp deploy/prot-spring.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable prot-spring` (아직 시작하지 않는다)
6. 배포 사용자가 비밀번호 없이 서비스만 다시 시작할 수 있게 `/etc/sudoers.d/prot-spring` (visudo 로): `<배포 사용자> ALL=(root) NOPASSWD: /usr/bin/systemctl restart prot-spring`
7. 스크립트 받기: `mkdir -p ~/prot-spring-deploy && cp <저장소>/deploy/server-deploy/run.sh ~/prot-spring-deploy/ && chmod +x ~/prot-spring-deploy/run.sh`. 스크립트를 고치면 서버에도 다시 복사해야 한다.

## 2. 첫 기동 순서

1. 환경 점검: 환경 파일을 불러온 셸에서 `set -a; . /etc/prot/spring.env; set +a; sh deploy/preflight.sh` (값은 출력되지 않고 있음/빠짐만 나온다. 빠짐이 없어야 한다.)
2. 지금 커밋을 한 번 직접 배포: `PORT=8090 ~/prot-spring-deploy/run.sh dev` (jar 를 만들어 `/opt/prot-spring/releases/` 에 두고 `/opt/prot-spring/app.jar` 링크를 걸고 서비스를 시작한다. 빌드와 기동에 몇 분 걸린다.)
3. 확인: `tail ~/prot-spring-deploy/log` 에 `deployed ...` 가 있어야 하고, `curl -s http://127.0.0.1:8090/actuator/health` (운영은 8080) 가 `{"status":"UP"}`, `systemctl status prot-spring` 이 active.
4. cron 등록 (`crontab -e`): 
   `*/2 * * * * PORT=8090 $HOME/prot-spring-deploy/run.sh dev`
   운영 서버는 `... run.sh prod` (main 은 CI 통과 뒤).
5. (개발 서버) 손으로 실행해도 cron 과 같은 포트를 쓰게 한다: `echo PORT=8090 > ~/prot-spring-deploy/config`. 위의 `PORT=8090` 은 이 파일이 있으면 생략해도 된다.
6. 이미 떠 있는 커밋을 다시 배포하지 않게 하려면 설치 직후 `~/prot-spring-deploy/run.sh dev mark`.

## 3. 평소

- 로그: `~/prot-spring-deploy/log` (빌드 실패, 되돌림, 배포 완료가 한 줄씩. 환경 값은 찍히지 않는다). 알림은 이 파일에만 남는다.
- 되돌리기: `~/prot-spring-deploy/run.sh dev rollback` (직전 릴리스) 또는 `rollback <릴리스 폴더 이름>`. 개발 서버는 `~/prot-spring-deploy/config` 에 `PORT=8090` 을 적어 두어야 한다 (없으면 손으로 친 명령이 8080 의 Reverb 를 health 로 보고 "UP 이 아니다" 로 되돌린 릴리스를 다시 띄운다. 아래 2장 5번). 릴리스는 최근 4개를 보관한다 (`KEEP`).
- 실패한 커밋을 다시 시도: `~/prot-spring-deploy/api.prot.co.kr-spring.dev.sha` 파일 삭제 (실패한 커밋을 2분마다 다시 배포하지 않으려고 먼저 기록해 둔다).
- 한 번에 한 배포만: 이미 도는 중이면 조용히 끝난다 (`~/prot-spring-deploy/lock.dev`, 죽은 프로세스의 잠금은 자동으로 지운다).
- 바꿀 수 있는 값(환경 변수로 서버의 cron 줄이나 셸에 지정): `REPO`(저장소 주소), `ROOT`(기본 /opt/prot-spring), `STATE`, `PORT`(기본 8080, 환경 파일의 `SERVER_PORT` 와 같게), `HEALTH_URL`(기본 http://127.0.0.1:$PORT/actuator/health), `HEALTH_WAIT`(UP 대기 초, 기본 90), `RESTART_CMD`, `BUILD`, `KEEP`.

## 4. 동작 순서 (run.sh dev)

1. `git ls-remote` 로 브랜치 커밋 확인 → 지난번 배포한 커밋과 같으면 끝.
2. (prod 만) GitHub check-runs 에서 `Gate`, `API` 가 success 인지 확인.
3. 커밋을 `$STATE` 에 기록(실패해도 재시도 폭주 방지) → 얕은 clone → `bootJar` (테스트는 CI 가 이미 돌렸으므로 `-x test`).
4. `releases/<커밋7자리>-<시각>/app.jar` 에 두고 `app.jar` 링크를 바꾼 뒤 `systemctl restart prot-spring`.
5. 최대 90초 동안 `/actuator/health` 가 UP 인지 본다. 아니면 링크를 이전 jar 로 돌리고 다시 시작해, 되돌렸는지 로그에 남기고 실패로 끝낸다.

## 5. 시험 기록

2026-12-28 로컬에서 가짜 저장소(git 로컬 경로)와 systemd 대신 간단한 프로세스 관리 스크립트로 시험했다: 첫 배포, 일부러 깨뜨린 jar 의 자동 되돌림(health 가 UP 이 안 됨 → 이전 jar 로 복구, 같은 커밋은 재시도 안 함), `rollback` 명령, 잠금.
