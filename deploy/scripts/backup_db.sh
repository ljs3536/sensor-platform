#!/usr/bin/env bash
# 일일 백업: MariaDB 논리 덤프(+선택: 평면도·사진·AI 모델 파일) → BACKUP_DIR, 오래된 백업 정리.
#
#   scripts/backup_db.sh              # .env의 BACKUP_FILES·BACKUP_KEEP_DAYS를 따름
#   scripts/backup_db.sh --db-only    # DB만
#
# cron 예: 매일 04:00
#   0 4 * * * /opt/sensor-platform/scripts/backup_db.sh >> /opt/sensor-platform/data/backup/backup.log 2>&1
#
# - 덤프는 --single-transaction(InnoDB 일관 스냅샷)이라 서비스를 멈추지 않는다.
# - 비밀번호는 호스트 명령줄에 나타나지 않는다(컨테이너 안의 MARIADB_ROOT_PASSWORD를 사용).
# - 완료 표시("Dump completed")와 gzip 무결성을 확인한 뒤에만 최종 이름으로 바꾼다(실패 시 반쪽 파일 남기지 않음).
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/_common.sh"

DB_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --db-only) DB_ONLY=1 ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) die "알 수 없는 옵션: $arg" ;;
  esac
done

KEEP_DAYS="$(env_get BACKUP_KEEP_DAYS 30)"
WITH_FILES="$(env_get BACKUP_FILES 1)"
[ "$DB_ONLY" = 1 ] && WITH_FILES=0

container_running "$MARIADB_CONTAINER" || die "DB 컨테이너($MARIADB_CONTAINER)가 실행 중이 아닙니다."
mkdir -p "$BACKUP_DIR"
STAMP="$(date +%Y%m%d_%H%M%S)"
DB_OUT="$BACKUP_DIR/db_${STAMP}.sql.gz"
PART="$BACKUP_DIR/.db_${STAMP}.sql.gz.part"
trap 'rm -f "$PART" "$BACKUP_DIR"/.files_"${STAMP}"_*.part' EXIT

log "DB 백업 시작 → $DB_OUT"
docker exec "$MARIADB_CONTAINER" sh -c \
  'exec mariadb-dump -uroot -p"$MARIADB_ROOT_PASSWORD" --single-transaction --quick --routines --triggers --events --hex-blob --default-character-set=utf8mb4 "$MARIADB_DATABASE"' \
  | gzip -c > "$PART"
gzip -t "$PART" || die "백업 파일 압축이 손상되었습니다."
gzip -dc "$PART" | tail -n 1 | grep -q "Dump completed" || die "덤프가 끝까지 기록되지 않았습니다(Dump completed 없음)."
mv "$PART" "$DB_OUT"
log "DB 백업 완료 ($(du -h "$DB_OUT" | cut -f1))"

# 파일 백업: 컨테이너 안의 /data/<dir>을 tar로 받는다(bind mount·named volume 모두 같은 방식).
backup_dir_of() {
  local container="$1" dir="$2" out part
  out="$BACKUP_DIR/files_${STAMP}_${dir}.tar.gz"
  part="$BACKUP_DIR/.files_${STAMP}_${dir}.part"
  if ! container_running "$container"; then
    log "건너뜀: $dir ($container 미실행)"
    return 0
  fi
  docker exec "$container" tar -czf - -C /data "$dir" > "$part"
  gzip -t "$part" || die "$dir 백업 압축이 손상되었습니다."
  mv "$part" "$out"
  log "파일 백업 완료: $dir ($(du -h "$out" | cut -f1))"
}
if [ "$WITH_FILES" = 1 ]; then
  backup_dir_of "$SPRING_CONTAINER" site_files
  backup_dir_of "$COMPUTE_CONTAINER" models
fi

# 보관 기간 정리(0이면 정리 안 함)
if [ "$KEEP_DAYS" -gt 0 ] 2>/dev/null; then
  removed="$(find "$BACKUP_DIR" -maxdepth 1 -type f \( -name 'db_*.sql.gz' -o -name 'files_*.tar.gz' \) -mtime +"$KEEP_DAYS" -print -delete | wc -l | tr -d ' ')"
  [ "$removed" != 0 ] && log "보관 기간(${KEEP_DAYS}일) 지난 백업 ${removed}개 삭제"
fi
log "백업 끝"
