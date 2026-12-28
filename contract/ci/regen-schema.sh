#!/bin/bash
# contract/ci/schema.sql 을 PHP 저장소의 마이그레이션 전체를 적용한 빈 DB 에서 다시 만든다 (CI 의 mysql:8.4 와 같은 버전).
# 사용: bash contract/ci/regen-schema.sh <PHP 저장소 경로>     (최신 dev 를 받아 둔 PHP 저장소. 그 저장소의 브랜치는 바꾸지 않는다)
# 데이터는 넣지 않는다 (--no-data). 끝나면 임시 컨테이너를 지운다. 만든 뒤 DB_CONTAINER 없이 CI 와 같은 방법으로 contract/schema_check.py 를 돌려 확인한다
set -e
PHP_DIR="${1:?PHP 저장소 경로를 주세요}"
PHP_BIN="${PHP_BIN:-/opt/homebrew/opt/php@8.5/bin/php}"
HERE="$(cd "$(dirname "$0")" && pwd)"
NAME=prot-schema-gen
PORT="${SCHEMA_GEN_PORT:-3322}"
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
cleanup
docker run -d --name "$NAME" -p "127.0.0.1:$PORT:3306" -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=prot mysql:8.4 >/dev/null
for i in $(seq 1 60); do docker exec "$NAME" mysql -uroot -proot -e 'select 1' prot >/dev/null 2>&1 && break; sleep 2; done
( cd "$PHP_DIR" && DB_CONNECTION=mysql DB_HOST=127.0.0.1 DB_PORT="$PORT" DB_DATABASE=prot DB_USERNAME=root DB_PASSWORD=root \
    CACHE_STORE=array SESSION_DRIVER=array QUEUE_CONNECTION=sync "$PHP_BIN" artisan migrate --force > /dev/null )
echo "적용한 마이그레이션 $(docker exec "$NAME" mysql -uroot -proot -N -e 'select count(*) from migrations' prot 2>/dev/null)개 (PHP 저장소 $(git -C "$PHP_DIR" rev-parse --short HEAD))"
docker exec "$NAME" mysqldump -uroot -proot --no-data --skip-comments --routines=false prot 2>/dev/null > "$HERE/schema.sql"
echo "$(grep -c '^CREATE TABLE' "$HERE/schema.sql") 개 테이블을 $HERE/schema.sql 에 썼습니다"
