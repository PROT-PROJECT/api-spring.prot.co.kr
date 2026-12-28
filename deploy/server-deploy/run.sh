#!/usr/bin/env bash
# 서버의 cron 이 2분마다 실행한다 (PHP 저장소의 server-deploy.sh 와 같은 방식). 브랜치에 새 커밋이 있으면 jar 를 만들어 배포한다.
#   run.sh dev|prod                  새 커밋이 있으면 배포 (dev 는 바로, prod 는 CI 필수 검사 통과 뒤)
#   run.sh dev|prod mark             지금 커밋은 배포한 것으로 기록만 (설치할 때)
#   run.sh dev|prod rollback [릴리스]  직전(또는 지정한) 릴리스로 되돌림
# 환경 파일(/etc/prot/spring.env)은 systemd 만 읽는다. 이 스크립트는 읽지도 출력하지도 않는다 (값이 로그에 남지 않게 set -x 도 쓰지 않는다).
# 알림은 로그 파일($STATE/log)에만 남긴다.
set -eo pipefail
set +x

NAME=api.prot.co.kr-spring
ROOT=${ROOT:-/opt/prot-spring}                  # releases/ 와 app.jar(현재 릴리스로 가는 링크)가 여기 있다. systemd 의 ExecStart 가 $ROOT/app.jar 를 쓴다
STATE=${STATE:-$HOME/prot-spring-deploy}   # 웹·PHP 자동 배포의 ~/prot-deploy 와 다른 폴더 (같은 이름이면 그쪽 run.sh 를 덮어쓴다)
REPO=${REPO:-https://github.com/PROT-PROJECT/api-spring.prot.co.kr.git}   # 저장소 주소는 서버에서 REPO=... 로 지정해도 된다
REQUIRED=${REQUIRED:-"Gate API"}                # prod 에서 성공해야 하는 CI 검사 이름
CI_API=${CI_API:-https://api.github.com/repos/PROT-PROJECT/api-spring.prot.co.kr}
RESTART_CMD=${RESTART_CMD:-sudo systemctl restart prot-spring}
# 서버별 설정($STATE/config, 예: PORT=8090 한 줄)이 있으면 읽는다. 손으로 실행해도 cron 과 같은 값을 쓰게 하려는 것 (값은 쓰지 않는다)
if [ -f "$STATE/config" ]; then . "$STATE/config"; fi
PORT=${PORT:-8080}                              # 환경 파일의 SERVER_PORT 와 같게. 개발 서버는 8080 을 Reverb 가 써서 8090
HEALTH_URL=${HEALTH_URL:-http://127.0.0.1:$PORT/actuator/health}
HEALTH_WAIT=${HEALTH_WAIT:-90}                  # 기동을 기다리는 최대 초
BUILD=${BUILD:-auto}                            # auto: JDK 21 이 있으면 gradle, 없으면 docker. gradle | docker 로 고정할 수 있다
KEEP=${KEEP:-4}                                 # 보관할 릴리스 수

TARGET_ENV=$1
ACTION=${2:-deploy}
case "$TARGET_ENV" in
  dev) BRANCH=dev ;;
  prod) BRANCH=main ;;
  *) echo "사용법: $0 dev|prod [mark|rollback [릴리스]]" >&2; exit 1 ;;
esac

mkdir -p "$STATE" "$ROOT/releases"
LOG=$STATE/log
# cron 에서는 로그 파일에만, 손으로 실행하면 화면에도 보인다
if [ -t 1 ]; then exec > >(tee -a "$LOG") 2>&1; else exec >>"$LOG" 2>&1; fi
log() { echo "$(date '+%F %T') $NAME $TARGET_ENV $*"; }

# 한 번에 한 배포만 (mkdir 은 원자적이다). 죽은 프로세스가 남긴 잠금은 지운다
LOCK=$STATE/lock.$TARGET_ENV
if ! mkdir "$LOCK" 2>/dev/null; then
  OLD=$(cat "$LOCK/pid" 2>/dev/null || true)
  if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then exit 0; fi
  rm -rf "$LOCK"; mkdir "$LOCK" || exit 0
fi
echo $$ > "$LOCK/pid"
SRC=
cleanup() { [ -z "$SRC" ] || rm -rf "$SRC"; rm -rf "$LOCK"; }
trap cleanup EXIT

CUR=$ROOT/app.jar
MARK=$STATE/$NAME.$TARGET_ENV.sha

healthy() {   # 최대 HEALTH_WAIT 초 안에 /actuator/health 가 UP 이어야 한다
  local i=0
  while [ $i -lt "$HEALTH_WAIT" ]; do
    if curl -fsS --max-time 3 "$HEALTH_URL" 2>/dev/null | grep -q '"status" *: *"UP"'; then return 0; fi
    sleep 2; i=$((i + 2))
  done
  return 1
}

ci_passed() {
  curl -fsS "$CI_API/commits/$1/check-runs?per_page=100" |
    REQUIRED="$REQUIRED" python3 -c 'import json,os,sys
runs=json.load(sys.stdin)["check_runs"]
ok=all(any(r["name"]==n and r["conclusion"]=="success" for r in runs) for n in os.environ["REQUIRED"].split())
sys.exit(0 if ok else 1)'
}

build_jar() {   # $1: 소스 폴더, $2: 결과 jar 경로
  local mode=$BUILD
  if [ "$mode" = auto ]; then
    if command -v java >/dev/null && java -version 2>&1 | grep -q '"21'; then mode=gradle; else mode=docker; fi
  fi
  if [ "$mode" = gradle ]; then
    (cd "$1" && ${GRADLE_CMD:-./gradlew --no-daemon} bootJar -x test -q)
    cp "$(ls -1 "$1"/build/libs/*.jar | grep -v -- '-plain' | head -n 1)" "$2"
  else
    # 서버에 JDK 가 없을 때: 저장소의 Dockerfile 빌드 단계에서 jar 만 꺼낸다
    local img=prot-spring-build:$$
    docker build -q --target build -t "$img" "$1" >/dev/null
    local cid; cid=$(docker create "$img")
    docker cp "$cid:/app.jar" "$2"; docker rm "$cid" >/dev/null
    docker rmi "$img" >/dev/null 2>&1 || true
  fi
}

restart() { $RESTART_CMD; }

deploy() {
  SRC=$(mktemp -d)
  git clone -q --depth 1 --branch "$BRANCH" "$REPO" "$SRC"
  local sha; sha=$(git -C "$SRC" rev-parse HEAD)
  local rel=$ROOT/releases/${sha:0:7}-$(date +%Y%m%d%H%M%S)
  mkdir -p "$rel"
  if ! build_jar "$SRC" "$rel/app.jar"; then
    log "빌드 실패 ${sha:0:7}: 배포하지 않음"; rm -rf "$rel"; exit 1
  fi
  local prev; prev=$(readlink "$CUR" || true)
  ln -sfn "$rel/app.jar" "$CUR"
  restart
  if ! healthy; then
    log "새 릴리스 ${sha:0:7} 가 UP 이 되지 않아 이전 릴리스로 되돌림"
    if [ -n "$prev" ] && [ -f "$prev" ]; then
      ln -sfn "$prev" "$CUR"; restart
      healthy && log "이전 릴리스($(basename "$(dirname "$prev")"))로 복구함" || log "이전 릴리스도 UP 이 되지 않음: 손으로 확인 필요"
    else
      log "되돌릴 이전 릴리스가 없음"
    fi
    rm -rf "$rel"; exit 1
  fi
  ls -1dt "$ROOT"/releases/* | tail -n +$((KEEP + 1)) | xargs -r rm -rf
  log "deployed $(basename "$rel")"
}

rollback() {   # $1: 릴리스 폴더 이름. 비우면 직전 릴리스
  local now; now=$(readlink "$CUR" || true)
  local target
  if [ -n "$1" ]; then
    case "$1" in */*|..*) echo "release 이름이 올바르지 않습니다" >&2; exit 1;; esac
    target=$ROOT/releases/$1/app.jar
  else
    target=$(ls -1dt "$ROOT"/releases/*/app.jar | grep -Fvx "$now" | head -n 1)
  fi
  [ -f "$target" ] || { log "되돌릴 릴리스가 없습니다: $target"; exit 1; }
  ln -sfn "$target" "$CUR"; restart
  if ! healthy; then
    [ -z "$now" ] || { ln -sfn "$now" "$CUR"; restart; }
    log "되돌린 릴리스가 UP 이 되지 않아 원래대로 복구"; exit 1
  fi
  log "rolled back to $(basename "$(dirname "$target")")"
}

if [ "$ACTION" = rollback ]; then rollback "$3"; exit; fi

SHA=$(git ls-remote "$REPO" "refs/heads/$BRANCH" | cut -f1)
[ -n "$SHA" ] || { log "$BRANCH 커밋을 읽지 못했습니다"; exit 1; }
if [ "$ACTION" = mark ]; then echo "$SHA" > "$MARK"; log "기록 $SHA"; exit 0; fi
[ "$SHA" != "$(cat "$MARK" 2>/dev/null || true)" ] || exit 0
[ "$TARGET_ENV" != prod ] || ci_passed "$SHA" || exit 0

# 실패한 커밋을 2분마다 다시 배포하지 않게 먼저 기록한다. 다시 하려면 $MARK 를 지운다
echo "$SHA" > "$MARK"
log "시작 $SHA"
deploy
