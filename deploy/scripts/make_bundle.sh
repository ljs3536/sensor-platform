#!/usr/bin/env bash
# 폐쇄망 현장 납품 번들 만들기 (개발 PC에서 실행)
#
#   deploy/scripts/make_bundle.sh --tag 2026.12.16 [--out dist] [--no-build] [--with-mosquitto] [--dry-run]
#
# 결과: <out>/sensor-platform-<tag>.tar.gz
#   docker-compose.yml        (= deploy/docker-compose.prod.yml)
#   .env.example              (= deploy/.env.prod.example, APP_TAG=<tag>)
#   install.sh                현장 설치·업데이트
#   scripts/                  backup_db.sh · restore_db.sh · restore_files.sh
#   mariadb/conf.d/custom.cnf · mosquitto/config/mosquitto.conf
#   images/sensor-images-<tag>.tar   spring-api · ingestor · compute-ai · mariadb:11 (+ mosquitto)
#   docs/운영-배포-가이드.md · SHA256SUMS
#
# --no-build: 이미 만든 이미지(sensor-*:latest)를 그대로 태그해 넣는다.
# --dry-run : 이미지 저장 없이 번들 구성만 확인(빠른 점검용).
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/_common.sh"
REPO_DIR="$(cd "$DEPLOY_DIR/.." && pwd)"

TAG="$(date +%Y.%m.%d)" OUT="$REPO_DIR/dist" BUILD=1 MOSQ=0 DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:?}"; shift ;;
    --out) OUT="${2:?}"; shift ;;
    --no-build) BUILD=0 ;;
    --with-mosquitto) MOSQ=1 ;;
    --dry-run) DRY=1 ;;
    -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
    *) die "알 수 없는 옵션: $1" ;;
  esac
  shift
done
case "$TAG" in *[!A-Za-z0-9._-]*|"") die "태그는 영문·숫자·. _ - 만 쓸 수 있습니다: $TAG" ;; esac

APP_IMAGES=(sensor-spring-api sensor-ingestor sensor-compute-ai)
BASE_IMAGES=(mariadb:11)
[ "$MOSQ" = 1 ] && BASE_IMAGES+=(eclipse-mosquitto:2)

if [ "$BUILD" = 1 ] && [ "$DRY" = 0 ]; then
  log "이미지 빌드 (개발 compose)"
  (cd "$DEPLOY_DIR" && docker compose -f docker-compose.yml build spring-api ingestor compute-ai)
fi

NAME="sensor-platform-$TAG"
STAGE="$OUT/.stage-$TAG"
rm -rf "$STAGE"
mkdir -p "$STAGE/$NAME"/{scripts,images,docs,mariadb/conf.d,mosquitto/config}
B="$STAGE/$NAME"

cp "$DEPLOY_DIR/docker-compose.prod.yml" "$B/docker-compose.yml"
sed -E "s/^APP_TAG=.*/APP_TAG=$TAG/" "$DEPLOY_DIR/.env.prod.example" > "$B/.env.example"
cp "$DEPLOY_DIR/scripts/install.sh" "$B/install.sh"
cp "$DEPLOY_DIR/scripts/_common.sh" "$DEPLOY_DIR/scripts/backup_db.sh" "$DEPLOY_DIR/scripts/restore_db.sh" "$DEPLOY_DIR/scripts/restore_files.sh" "$B/scripts/"
cp "$DEPLOY_DIR/mariadb/conf.d/custom.cnf" "$B/mariadb/conf.d/"
cp "$DEPLOY_DIR/mosquitto/config/mosquitto.conf" "$B/mosquitto/config/"
[ -f "$REPO_DIR/docs/운영-배포-가이드.md" ] && cp "$REPO_DIR/docs/운영-배포-가이드.md" "$B/docs/"

# 윈도우에서 만들어도 리눅스에서 돌도록 줄끝(CRLF→LF) 정리 + 실행 권한
for f in "$B"/install.sh "$B"/scripts/*.sh "$B"/docker-compose.yml "$B"/.env.example "$B"/mariadb/conf.d/custom.cnf "$B"/mosquitto/config/mosquitto.conf; do
  sed -i 's/\r$//' "$f"
done
chmod +x "$B"/install.sh "$B"/scripts/*.sh

if [ "$DRY" = 0 ]; then
  refs=()
  for img in "${APP_IMAGES[@]}"; do
    docker image inspect "$img:latest" >/dev/null 2>&1 || die "이미지가 없습니다: $img:latest (--no-build 없이 실행해 빌드하세요)"
    docker tag "$img:latest" "$img:$TAG"
    refs+=("$img:$TAG")
  done
  for img in "${BASE_IMAGES[@]}"; do
    docker image inspect "$img" >/dev/null 2>&1 || docker pull "$img"
    refs+=("$img")
  done
  log "이미지 저장: ${refs[*]}"
  docker save -o "$B/images/sensor-images-$TAG.tar" "${refs[@]}"
else
  log "dry-run: 이미지 저장 생략"
fi

(cd "$B" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
mkdir -p "$OUT"
# tar에 'C:/...' 같은 경로를 주면 원격 호스트로 해석하므로(Windows Git Bash) 출력 폴더 안에서 상대 경로로 묶는다.
(cd "$OUT" && tar -czf "$NAME.tar.gz" -C ".stage-$TAG" "$NAME")
rm -rf "$STAGE"
log "번들 완료: $OUT/$NAME.tar.gz ($(du -h "$OUT/$NAME.tar.gz" | cut -f1))"
