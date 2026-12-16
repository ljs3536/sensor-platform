#!/usr/bin/env bash
# 운영 스크립트 공통: 경로·.env 읽기·컨테이너 이름.
# 저장소(deploy/scripts)와 납품 번들(scripts/) 양쪽에서 같은 구조로 동작한다: DEPLOY_DIR = scripts의 상위 폴더.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="${ENV_FILE:-$DEPLOY_DIR/.env}"

# .env에서 KEY 값을 읽는다(셸로 source하지 않음: 값에 특수문자가 있어도 안전). 없으면 기본값.
# 우선순위: 이미 설정된 환경 변수 > .env > 기본값
env_get() {
  local key="$1" def="${2:-}" val=""
  if [ -n "${!key:-}" ]; then
    printf '%s' "${!key}"
    return
  fi
  if [ -f "$ENV_FILE" ]; then
    val="$(grep -E "^[[:space:]]*${key}=" "$ENV_FILE" | tail -n 1 | sed -E "s/^[[:space:]]*${key}=//; s/\r$//; s/^\"(.*)\"$/\1/; s/^'(.*)'$/\1/")"
  fi
  if [ -n "$val" ]; then printf '%s' "$val"; else printf '%s' "$def"; fi
}

abs_path() {
  # 상대 경로는 DEPLOY_DIR 기준으로 바꾼다
  case "$1" in
    /*|[A-Za-z]:/*|[A-Za-z]:\\*) printf '%s' "$1" ;;
    *) printf '%s' "$DEPLOY_DIR/${1#./}" ;;
  esac
}

DATA_DIR="$(abs_path "$(env_get DATA_DIR ./data)")"
BACKUP_DIR="$(abs_path "$(env_get BACKUP_DIR "$DATA_DIR/backup")")"
MARIADB_CONTAINER="$(env_get MARIADB_CONTAINER sensor-mariadb)"
SPRING_CONTAINER="$(env_get SPRING_CONTAINER sensor-spring-api)"
AI_CONTAINER="$(env_get AI_CONTAINER "$(env_get COMPUTE_CONTAINER sensor-ai)")"
INGESTOR_CONTAINER="$(env_get INGESTOR_CONTAINER sensor-ingestor)"

log() { printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"; }
die() { log "오류: $*" >&2; exit 1; }

container_running() {
  [ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" = "true" ]
}

# Git Bash(Windows)에서 docker exec 인자의 /경로가 C:/... 로 바뀌지 않게 한다(리눅스에서는 영향 없음).
export MSYS_NO_PATHCONV=1
