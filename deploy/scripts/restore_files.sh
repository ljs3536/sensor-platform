#!/usr/bin/env bash
# 파일 백업 복구: files_<시각>_site_files.tar.gz(평면도·사진) / files_<시각>_models.tar.gz(AI 모델)
#
#   scripts/restore_files.sh data/backup/files_20261216_040000_models.tar.gz [--clean] [--yes]
#
#   --clean  복구 전에 대상 폴더를 비운다(백업 이후 새로 생긴 파일까지 없애 백업 시점과 똑같이 맞출 때).
#            기본은 백업의 파일만 덮어쓴다.
# DB를 같은 시점 백업으로 복구한 뒤에 실행해야 모델·사진 목록과 파일이 맞는다.
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/_common.sh"

FILE="" CLEAN=0 YES=0
while [ $# -gt 0 ]; do
  case "$1" in
    --clean) CLEAN=1 ;;
    --yes) YES=1 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    -*) die "알 수 없는 옵션: $1" ;;
    *) FILE="$1" ;;
  esac
  shift
done
[ -f "$FILE" ] || die "파일이 없습니다: ${FILE:-(미지정)}"
gzip -t "$FILE" || die "백업 파일이 손상되었습니다: $FILE"

case "$(basename "$FILE")" in
  files_*_site_files.tar.gz) DIR=site_files; CONTAINER="$SPRING_CONTAINER" ;;
  files_*_models.tar.gz) DIR=models; CONTAINER="$COMPUTE_CONTAINER" ;;
  *) die "files_<시각>_site_files.tar.gz 또는 files_<시각>_models.tar.gz 파일이어야 합니다." ;;
esac
container_running "$CONTAINER" || die "$CONTAINER 가 실행 중이어야 합니다(docker compose up -d $CONTAINER)."

if [ "$YES" != 1 ]; then
  printf '%s 의 /data/%s 를 %s 로 복구합니다%s. 계속할까요? (yes 입력) ' "$CONTAINER" "$DIR" "$(basename "$FILE")" "$([ "$CLEAN" = 1 ] && echo '(기존 파일 삭제)')"
  read -r answer
  [ "$answer" = "yes" ] || die "취소했습니다."
fi
if [ "$CLEAN" = 1 ]; then
  docker exec -e DIR="$DIR" "$CONTAINER" sh -c 'find "/data/$DIR" -mindepth 1 -delete'
fi
docker exec -i "$CONTAINER" tar -xzf - -C /data < "$FILE"
log "복구 완료: /data/$DIR ← $(basename "$FILE")"
