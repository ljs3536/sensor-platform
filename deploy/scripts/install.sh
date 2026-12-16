#!/usr/bin/env bash
# 현장 설치·업데이트 (납품 번들 최상위에서 실행: bash install.sh)
#
#   1) 이미지 적재(images/*.tar)
#   2) 데이터 폴더 준비(DATA_DIR, 기본 ./data)
#   3) .env 없으면 .env.example을 복사하고 멈춤 → 비밀번호를 바꾼 뒤 다시 실행
#   4) 이미 돌고 있으면(업데이트) 먼저 DB 백업
#   5) docker compose up -d
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
chmod +x scripts/*.sh 2>/dev/null || true

if [ ! -f .env ]; then
  cp .env.example .env
  echo ".env를 만들었습니다. 'change_me' 값(비밀번호·토큰)을 모두 바꾼 뒤 다시 실행하세요: bash install.sh"
  exit 1
fi
if grep -Eq '^[A-Z_]+=change_me' .env; then
  echo "오류: .env에 아직 기본값(change_me)이 남아 있습니다. 바꾼 뒤 다시 실행하세요." >&2
  grep -E '^[A-Z_]+=change_me' .env | cut -d= -f1 | sed 's/^/  - /' >&2
  exit 1
fi

for tar in images/*.tar; do
  [ -f "$tar" ] || continue
  echo "이미지 적재: $tar"
  docker load -i "$tar"
done

DATA_DIR="$(grep -E '^DATA_DIR=' .env | tail -n1 | cut -d= -f2- | tr -d '\r')"
DATA_DIR="${DATA_DIR:-./data}"
mkdir -p "$DATA_DIR"/{mariadb,site_files,csv,spool,models,backup,mosquitto}

if [ "$(docker inspect -f '{{.State.Running}}' sensor-mariadb 2>/dev/null)" = "true" ]; then
  echo "업데이트 전 DB 백업"
  scripts/backup_db.sh --db-only
fi

docker compose up -d
echo
docker compose ps
echo
echo "설치/업데이트 완료. 브라우저: http://<서버주소>:$(grep -E '^SPRING_HOST_PORT=' .env | cut -d= -f2 | tr -d '\r')"
echo "일일 백업 등록(cron): 0 4 * * * $(pwd)/scripts/backup_db.sh >> $(pwd)/${DATA_DIR#./}/backup/backup.log 2>&1"
