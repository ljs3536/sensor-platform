#!/usr/bin/env bash
# DB 백업 복구 / 복구 리허설.
#
#   scripts/restore_db.sh data/backup/db_20261216_040000.sql.gz
#       운영 DB를 백업 시점으로 되돌린다. 순서: 현재 DB 안전 백업 → 앱 서비스(spring-api·ingestor·compute-ai) 정지
#       → DB 비우고 복구 → 앱 서비스 기동. 수신이 잠시 멈추므로 확인을 묻는다(--yes로 생략).
#
#   scripts/restore_db.sh data/backup/db_....sql.gz --target-db sensor_restore_test [--drop-after]
#       리허설: 운영 DB는 건드리지 않고 별도 DB에 복구한 뒤 테이블·행 수·스키마 버전을 운영 DB와 비교한다.
#
# 옵션: --yes (확인 생략) · --no-safety-backup (운영 복구 전 안전 백업 생략)
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/_common.sh"

FILE="" TARGET="" DROP_AFTER=0 YES=0 SAFETY=1
while [ $# -gt 0 ]; do
  case "$1" in
    --target-db) TARGET="${2:-}"; shift ;;
    --drop-after) DROP_AFTER=1 ;;
    --yes) YES=1 ;;
    --no-safety-backup) SAFETY=0 ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    -*) die "알 수 없는 옵션: $1" ;;
    *) FILE="$1" ;;
  esac
  shift
done
[ -n "$FILE" ] || die "복구할 백업 파일(db_*.sql.gz)을 지정하세요."
[ -f "$FILE" ] || die "파일이 없습니다: $FILE"
gzip -t "$FILE" || die "백업 파일이 손상되었습니다: $FILE"
container_running "$MARIADB_CONTAINER" || die "DB 컨테이너($MARIADB_CONTAINER)가 실행 중이 아닙니다."

LIVE_DB="$(docker exec "$MARIADB_CONTAINER" sh -c 'printf %s "$MARIADB_DATABASE"')"
[ -n "$TARGET" ] || TARGET="$LIVE_DB"
case "$TARGET" in *[!A-Za-z0-9_]*) die "DB 이름은 영문·숫자·_만 쓸 수 있습니다: $TARGET" ;; esac

# 컨테이너 안에서 root로 SQL 실행(비밀번호는 컨테이너 환경 변수 사용)
sql() { docker exec -i "$MARIADB_CONTAINER" sh -c 'exec mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" -N -B' <<<"$1"; }
import_into() {
  gzip -dc "$FILE" | docker exec -i -e TARGET_DB="$1" "$MARIADB_CONTAINER" sh -c 'exec mariadb -uroot -p"$MARIADB_ROOT_PASSWORD" "$TARGET_DB"'
}

if [ "$TARGET" != "$LIVE_DB" ]; then
  # ── 리허설: 별도 DB에 복구하고 비교 ─────────────────────────────
  log "리허설 복구: $FILE → $TARGET (운영 DB $LIVE_DB는 변경 없음)"
  sql "DROP DATABASE IF EXISTS \`$TARGET\`; CREATE DATABASE \`$TARGET\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
  import_into "$TARGET"
  log "복구 완료. 운영 DB와 비교(운영 DB는 백업 이후 수신분만큼 더 많을 수 있음):"
  tables="$(sql "SELECT table_name FROM information_schema.tables WHERE table_schema='$LIVE_DB' AND table_type='BASE TABLE' ORDER BY table_name;")"
  missing=0
  printf '  %-28s %12s %12s\n' "table" "backup" "live"
  for t in $tables; do
    live="$(sql "SELECT COUNT(*) FROM \`$LIVE_DB\`.\`$t\`;")"
    restored="$(sql "SELECT COUNT(*) FROM \`$TARGET\`.\`$t\`;" 2>/dev/null || echo "없음")"
    [ "$restored" = "없음" ] && missing=$((missing + 1))
    printf '  %-28s %12s %12s\n' "$t" "$restored" "$live"
  done
  v_live="$(sql "SELECT MAX(CAST(version AS UNSIGNED)) FROM \`$LIVE_DB\`.flyway_schema_history WHERE success=1;")"
  v_rest="$(sql "SELECT MAX(CAST(version AS UNSIGNED)) FROM \`$TARGET\`.flyway_schema_history WHERE success=1;")"
  log "스키마 버전: 백업 V$v_rest / 운영 V$v_live"
  if [ "$DROP_AFTER" = 1 ]; then
    sql "DROP DATABASE \`$TARGET\`;"
    log "리허설 DB($TARGET) 삭제"
  fi
  [ "$missing" = 0 ] || die "백업에 없는 테이블 ${missing}개(백업 이후 스키마가 바뀌었거나 백업이 불완전)."
  log "리허설 성공"
  exit 0
fi

# ── 운영 복구 ───────────────────────────────────────────────────
if [ "$YES" != 1 ]; then
  printf '운영 DB "%s"를 %s 시점으로 덮어씁니다. 복구 중 수신·화면이 멈춥니다. 계속할까요? (yes 입력) ' "$LIVE_DB" "$(basename "$FILE")"
  read -r answer
  [ "$answer" = "yes" ] || die "취소했습니다."
fi
if [ "$SAFETY" = 1 ]; then
  log "복구 전 현재 DB 안전 백업"
  "$SCRIPT_DIR/backup_db.sh" --db-only
fi
APPS=("$SPRING_CONTAINER" "$INGESTOR_CONTAINER" "$COMPUTE_CONTAINER")
log "앱 서비스 정지: ${APPS[*]}"
for c in "${APPS[@]}"; do docker stop "$c" >/dev/null 2>&1 || true; done
restart_apps() {
  log "앱 서비스 기동"
  for c in "${APPS[@]}"; do docker start "$c" >/dev/null 2>&1 || log "기동 실패: $c (docker compose up -d 로 확인)"; done
}
trap restart_apps EXIT
sql "DROP DATABASE IF EXISTS \`$LIVE_DB\`; CREATE DATABASE \`$LIVE_DB\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
import_into "$LIVE_DB"
log "운영 DB 복구 완료: $(basename "$FILE")"
log "주의: 평면도·사진·AI 모델 파일도 같은 시점으로 맞추려면 scripts/restore_files.sh로 files_* 백업을 복구하세요."
