#!/bin/bash
# 운영 DB 덤프로 전환 리허설을 한다 (운영 서버에는 닿지 않는다. 사용자가 로컬로 가져온 덤프 파일만 쓴다).
#
#   bash deploy/rehearsal.sh <덤프 파일>              새 MySQL 에 올려 마이그레이션을 맞추고 PHP 와 Spring 을 띄워 읽기 비교까지 한다
#   bash deploy/rehearsal.sh <덤프 파일> --cleanup    위와 같고, 끝나면(실패해도) 컨테이너, 볼륨, 임시 파일을 지운다
#   bash deploy/rehearsal.sh --cleanup                남아 있는 리허설 컨테이너, 볼륨, 서버, 임시 파일만 지운다
#
# 덤프는 개인정보라서: 저장소 안의 파일은 받지 않고(경로만 인자로), 컨테이너는 127.0.0.1 에만 열고, 작업 폴더는 권한 700 이다.
# 비교 결과는 값을 가려서(상태 코드, 배열 길이, 있고 없는 키 이름, 값이 다르다는 사실과 타입만) 저장한다. 응답 본문은 어디에도 저장하지 않는다.
# 덤프 형식: mysqldump 로 한 스키마를 받은 .sql 또는 .sql.gz (USE, CREATE DATABASE, DEFINER, GTID 줄은 올릴 때 걸러 낸다). 올리는 스키마 이름은 prot.
#
# 바꿀 수 있는 환경 변수 (기본값)
#   PHP_API_DIR   마이그레이션을 적용하고 띄울 PHP 서버 저장소 (저장소 옆 api.prot.co.kr). 이 폴더의 브랜치는 바꾸지 않는다. 최신 dev 로 맞춰 둔 것을 쓴다
#   MYSQL_PORT=3320  PHP_PORT=8330  SPRING_PORT=8331
#   REHEARSAL_DIR    작업 폴더 (${TMPDIR:-/tmp}/prot-rehearsal)
#   REHEARSAL_REPORT 비교 요약 파일 (${TMPDIR:-/tmp}/prot-rehearsal-report-<시각>.txt). 값이 없으니 저장소 밖에서 자유롭게 공유해도 된다
#   JAVA_HOME, PHP_BIN

REPO="$(cd "$(dirname "$0")/.." && pwd)"
PHP_API_DIR="${PHP_API_DIR:-$REPO/../api.prot.co.kr}"
PHP_BIN="${PHP_BIN:-/opt/homebrew/opt/php@8.5/bin/php}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
MYSQL_PORT="${MYSQL_PORT:-3320}"
PHP_PORT="${PHP_PORT:-8330}"
SPRING_PORT="${SPRING_PORT:-8331}"
WORK="${REHEARSAL_DIR:-${TMPDIR:-/tmp}/prot-rehearsal}"
CONTAINER=prot-rehearsal-mysql
VOLUME=prot-rehearsal-data
DB_PASS=root   # 127.0.0.1 에만 열리는 일회용 컨테이너. compare.py 가 같은 값을 쓴다

say() { printf '\n== %s\n' "$*"; }
die() { printf '중단: %s\n' "$*" >&2; exit 1; }

cleanup() {
  say "정리 (컨테이너, 볼륨, 서버, 임시 파일)"
  for f in "$WORK"/php.pid "$WORK"/spring.pid; do
    [ -f "$f" ] && kill "$(cat "$f")" 2>/dev/null
  done
  # 자식 프로세스(php -S 의 워커)까지 포트로 한 번 더 정리한다
  for p in "$PHP_PORT" "$SPRING_PORT"; do
    pids="$(lsof -ti "tcp:$p" -sTCP:LISTEN 2>/dev/null)"
    [ -n "$pids" ] && kill $pids 2>/dev/null
  done
  docker rm -f "$CONTAINER" >/dev/null 2>&1
  docker volume rm "$VOLUME" >/dev/null 2>&1
  rm -rf "$WORK"
  echo "지웠습니다. (비교 요약 파일은 값이 없어서 남겨 둡니다)"
}

if [ "$1" = "--cleanup" ] && [ -z "$2" ]; then cleanup; exit 0; fi
{ [ -z "$1" ] || [ "$1" = "-h" ] || [ "$1" = "--help" ]; } && { sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }

DUMP="$1"; AUTO_CLEAN=0
[ "$2" = "--cleanup" ] && AUTO_CLEAN=1
[ -f "$DUMP" ] || die "덤프 파일이 없습니다: $DUMP"
DUMP_ABS="$(cd "$(dirname "$DUMP")" && pwd)/$(basename "$DUMP")"
case "$DUMP_ABS" in
  "$REPO"/*|"$REPO") die "덤프는 저장소 안에 두지 않습니다 (개인정보). 저장소 밖 경로를 주세요" ;;
esac
case "$DUMP_ABS" in *.sql|*.sql.gz) ;; *) die "덤프는 .sql 또는 .sql.gz 여야 합니다" ;; esac

command -v docker >/dev/null || die "docker 가 없습니다"
docker info >/dev/null 2>&1 || die "docker 가 꺼져 있습니다"
[ -x "$PHP_BIN" ] || die "PHP 를 찾을 수 없습니다 (PHP_BIN): $PHP_BIN"
[ -f "$PHP_API_DIR/artisan" ] || die "PHP 서버 저장소를 찾을 수 없습니다 (PHP_API_DIR): $PHP_API_DIR"
[ -x "$JAVA_HOME/bin/java" ] || die "JDK 21 을 찾을 수 없습니다 (JAVA_HOME)"
docker ps -a --format '{{.Names}}' | grep -qx "$CONTAINER" && die "리허설 컨테이너가 이미 있습니다. 먼저 bash deploy/rehearsal.sh --cleanup"
for p in "$MYSQL_PORT" "$PHP_PORT" "$SPRING_PORT"; do
  lsof -ti "tcp:$p" -sTCP:LISTEN >/dev/null 2>&1 && die "포트 $p 가 이미 쓰이고 있습니다 (다른 작업 중이면 환경 변수로 바꾸세요)"
done
grep -q '^JWT_SECRET=.' "$PHP_API_DIR/.env" 2>/dev/null || die "PHP 저장소 .env 에 JWT_SECRET 이 없습니다 (PHP 와 Spring 이 같은 값이어야 토큰이 통합니다)"

umask 077
mkdir -p "$WORK" && chmod 700 "$WORK"
[ "$AUTO_CLEAN" = 1 ] && trap cleanup EXIT
REPORT="${REHEARSAL_REPORT:-${TMPDIR:-/tmp}/prot-rehearsal-report-$(date +%Y%m%d-%H%M%S).txt}"

echo "PHP 저장소: $PHP_API_DIR ($(git -C "$PHP_API_DIR" branch --show-current 2>/dev/null) $(git -C "$PHP_API_DIR" rev-parse --short HEAD 2>/dev/null))"
echo "Spring 저장소: $REPO ($(git -C "$REPO" branch --show-current 2>/dev/null) $(git -C "$REPO" rev-parse --short HEAD 2>/dev/null))"
echo "작업 폴더: $WORK"

# 1. MySQL
say "1/6 MySQL 컨테이너 ($CONTAINER, 127.0.0.1:$MYSQL_PORT)"
docker run -d --name "$CONTAINER" -p "127.0.0.1:$MYSQL_PORT:3306" -v "$VOLUME:/var/lib/mysql" \
  -e MYSQL_ROOT_PASSWORD="$DB_PASS" -e MYSQL_DATABASE=prot -e TZ=Asia/Seoul \
  mysql:8.0 --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci --default-time-zone=+09:00 >/dev/null || die "MySQL 컨테이너를 만들지 못했습니다"
for i in $(seq 1 60); do
  docker exec "$CONTAINER" mysqladmin ping -uroot -p"$DB_PASS" --silent >/dev/null 2>&1 && docker exec "$CONTAINER" mysql -uroot -p"$DB_PASS" -e 'select 1' prot >/dev/null 2>&1 && break
  sleep 2
done
docker exec "$CONTAINER" mysql -uroot -p"$DB_PASS" -e 'select 1' prot >/dev/null 2>&1 || die "MySQL 이 뜨지 않았습니다"

# 2. 덤프 올리기. 오류 메시지에는 값이 들어갈 수 있어 줄 번호만 보여 주고 전문은 작업 폴더에 둔다
say "2/6 덤프 올리기"
START=$(date +%s)
case "$DUMP_ABS" in *.gz) READER="gunzip -c" ;; *) READER="cat" ;; esac
$READER "$DUMP_ABS" \
  | sed -E '/^(USE |CREATE DATABASE )/d; /GTID_PURGED/d; /SQL_LOG_BIN/d; s/DEFINER=`[^`]*`@`[^`]*`//g' \
  | docker exec -i "$CONTAINER" mysql -uroot -p"$DB_PASS" --default-character-set=utf8mb4 prot 2>"$WORK/import.err"
RC=${PIPESTATUS[0]}${PIPESTATUS[2]}
if [ "$RC" != "00" ] || grep -q '^ERROR' "$WORK/import.err"; then
  grep '^ERROR' "$WORK/import.err" | head -3 | sed -E 's/^(ERROR [0-9]+ \([0-9A-Z]+\) at line [0-9]+).*/\1 (메시지는 값이 들어 있을 수 있어 가림, 전문: '"${WORK//\//\\/}"'\/import.err)/'
  die "덤프를 올리지 못했습니다"
fi
echo "올림 ($(( $(date +%s) - START ))초). 테이블 수: $(docker exec "$CONTAINER" mysql -uroot -p"$DB_PASS" -N -e "select count(*) from information_schema.tables where table_schema='prot'" 2>/dev/null)"

# 3. 마이그레이션 (이 DB 에만. PHP 저장소의 환경 변수 DB_* 를 덮어쓴다)
say "3/6 PHP 마이그레이션"
export DB_CONNECTION=mysql DB_HOST=127.0.0.1 DB_PORT="$MYSQL_PORT" DB_DATABASE=prot DB_USERNAME=root DB_PASSWORD="$DB_PASS" \
  QUEUE_CONNECTION=sync CACHE_STORE=array SESSION_DRIVER=array MAIL_MAILER=log BROADCAST_CONNECTION=null
( cd "$PHP_API_DIR" && "$PHP_BIN" artisan migrate:status 2>/dev/null ) > "$WORK/migrate-status.txt"
PENDING=$(grep -c 'Pending' "$WORK/migrate-status.txt")
echo "덤프에 없던(적용 안 된) 마이그레이션: ${PENDING}개"
grep 'Pending' "$WORK/migrate-status.txt" | sed -E 's/^ *//; s/ \.+ .*//' | head -30
if [ "$PENDING" -gt 0 ]; then
  ( cd "$PHP_API_DIR" && "$PHP_BIN" artisan migrate --force ) > "$WORK/migrate.out" 2>&1 || { echo "마이그레이션 실패. 전문(값이 들어 있을 수 있음): $WORK/migrate.out"; die "마이그레이션을 적용하지 못했습니다"; }
  echo "적용했습니다 (남은 Pending: $(cd "$PHP_API_DIR" && "$PHP_BIN" artisan migrate:status 2>/dev/null | grep -c Pending))"
fi

# 4. PHP
say "4/6 PHP 서버 (127.0.0.1:$PHP_PORT)"
( cd "$PHP_API_DIR" && PHP_CLI_SERVER_WORKERS=4 nohup "$PHP_BIN" -S "127.0.0.1:$PHP_PORT" server.php >"$WORK/php.log" 2>&1 & echo $! > "$WORK/php.pid" )

# 5. Spring (운영과 같이 jar 로)
say "5/6 Spring 서버 (127.0.0.1:$SPRING_PORT)"
( cd "$REPO" && ./gradlew --no-daemon -q bootJar -x test ) > "$WORK/build.log" 2>&1 || { tail -5 "$WORK/build.log"; die "Spring 을 빌드하지 못했습니다"; }
cp "$REPO"/build/libs/*-SNAPSHOT.jar "$WORK/app.jar"
JWT_SECRET="$(grep '^JWT_SECRET=' "$PHP_API_DIR/.env" | head -1 | cut -d= -f2-)" \
SERVER_PORT="$SPRING_PORT" PROT_ENVIRONMENT=local \
SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:$MYSQL_PORT/prot?serverTimezone=Asia/Seoul&characterEncoding=UTF-8" \
SPRING_DATASOURCE_USERNAME=root SPRING_DATASOURCE_PASSWORD="$DB_PASS" \
  nohup "$JAVA_HOME/bin/java" -jar "$WORK/app.jar" >"$WORK/spring.log" 2>&1 &
echo $! > "$WORK/spring.pid"
for i in $(seq 1 60); do
  curl -s -o /dev/null "http://127.0.0.1:$SPRING_PORT/actuator/health" && curl -s -o /dev/null "http://127.0.0.1:$PHP_PORT/api/centers/1" && break
  sleep 2
done
curl -s "http://127.0.0.1:$SPRING_PORT/actuator/health" | grep -q '"UP"' || { tail -5 "$WORK/spring.log" | cut -c1-200; die "Spring 이 뜨지 않았습니다 (로그: $WORK/spring.log)"; }
curl -s -o /dev/null "http://127.0.0.1:$PHP_PORT/api/centers/1" || die "PHP 가 뜨지 않았습니다 (로그: $WORK/php.log)"
echo "둘 다 떴습니다"

# 6. 읽기 비교 (값 가림)
say "6/6 읽기 비교 (contract/compare.py, 값은 가림)"
( cd "$REPO" && MASK=1 DB_PORT="$MYSQL_PORT" PHP_API_DIR="$PHP_API_DIR" python3 -u contract/compare.py "http://127.0.0.1:$PHP_PORT" "http://127.0.0.1:$SPRING_PORT" ) > "$WORK/compare.txt" 2>&1
RESULT=$?
{
  echo "리허설 읽기 비교 요약 $(date '+%Y-%m-%d %H:%M')"
  echo "PHP: $(git -C "$PHP_API_DIR" branch --show-current 2>/dev/null) $(git -C "$PHP_API_DIR" rev-parse --short HEAD 2>/dev/null) / Spring: $(git -C "$REPO" branch --show-current 2>/dev/null) $(git -C "$REPO" rev-parse --short HEAD 2>/dev/null)"
  echo "덤프에 없던 마이그레이션: ${PENDING}개"
  tail -n 1 "$WORK/compare.txt"
  echo
  echo "다른 경로 (값 없음):"
  grep -A8 '^FAIL' "$WORK/compare.txt" | grep -v '^--$'
} > "$REPORT"
chmod 600 "$REPORT"
cat "$REPORT" | head -60
echo
echo "요약 파일: $REPORT (전체 $(grep -c '^FAIL' "$WORK/compare.txt")건 실패)"
[ "$AUTO_CLEAN" = 1 ] || echo "끝나면 지우세요: bash deploy/rehearsal.sh --cleanup (컨테이너 $CONTAINER, 볼륨 $VOLUME, 작업 폴더 $WORK 에 개인정보가 있습니다)"
exit $RESULT
