# 통합 센서 플랫폼 API 상세 명세서

> **기준:** [통합-아키텍처-설계안.md](통합-아키텍처-설계안.md) · [통합-DB-DDL-설계서.md](통합-DB-DDL-설계서.md)  
> - **Part 1 (외부 REST API):** `React + Vite SPA` ↔ `spring-api` (유일한 외부 진입점, HttpOnly JDBC 세션 + CSRF)  
> - **Part 2 (내부 HTTP API):** `spring-api` ↔ `sensor-compute-ai` / `sensor-ingestor` (Docker 내부망 전용, `X-Internal-Token` 필수)

---

## 0. 공통 규약

### 0.1 오류 응답 형식 (RFC 7807 · Spring 6 `ProblemDetail` + 확장 필드 `code`)
```json
{
  "type": "about:blank",
  "title": "Forbidden",
  "status": 403,
  "detail": "해당 센서에 대한 접근 권한이 없습니다.",
  "instance": "/api/models/12",
  "code": "FORBIDDEN_MAC"
}
```

| HTTP 상태 | 의미 |
| :---: | --- |
| `400` | 입력값 검증 실패 (임계치 `<= 0`, 잘못된 포트/기간/파라미터 등) |
| `401` | 미로그인 또는 세션 만료 → React가 `/login`으로 이동 |
| `403` | 역할 부족 또는 할당되지 않은 MAC 접근 (IDOR 및 다중 MAC 중 1대라도 비허용 시 전체 거절) |
| `404` | 리소스 없음 |
| `409` | 이름 중복, 동시 학습 충돌, 학습 중(`training`) 모델 삭제 시도 |
| `502` / `503` | 내부 `sensor-compute-ai` 또는 `sensor-ingestor` 장애·타임아웃 |

### 0.2 HTTP 메서드 및 보안 규약
- **메서드 규칙:** 부분 수정 `PATCH`, 전체 교체 `PUT`, 생성/액션 `POST`, 삭제 `DELETE`.
- **세션·CSRF:** `JSESSIONID` (`HttpOnly; SameSite=Lax`, HTTPS 시 `Secure`) + `XSRF-TOKEN` 쿠키 / `X-XSRF-TOKEN` 헤더. (`spring.session.jdbc.initialize-schema=never`)
- **동적 역할·세부 탭 권한 강제:** `app_role.allowed_pages`(17개 메뉴·세부 탭 키)에 따라 React가 메뉴/탭을 필터링하고, 백엔드 `PagePermissionInterceptor`가 미허용 API 호출을 `403 FORBIDDEN_ROLE`로 차단한다.
- **헬스체크 분리(K8s Probe 호환):** 모든 서비스는 `/health/live`(생존)와 `/health/ready`(DB·워커 준비)를 제공한다.

---

## Part 1. 외부 REST API (`React SPA ↔ spring-api`)

### 1.1 헬스 · 인증 · 시스템 설정 (`/api/health`, `/api/auth`, `/api/settings`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/health/live` | 공개 | Spring 프로세스 생존 확인 (`200 {ok: true}`, DB 미조회) |
| `GET /api/health/ready` | 공개 | MariaDB 연결 포함 준비 상태 확인 (`200` / `503`) |
| `GET /api/auth/csrf` | 공개 | CSRF 토큰 발급 및 `XSRF-TOKEN` 쿠키 초기화 (`{token, headerName}`) |
| `POST /api/auth/login` | 공개 | `{username, password}` 로그인. 5회 연속 실패 시 15분 잠금 + `audit_log` |
| `POST /api/auth/logout` | 로그인 | 세션 무효화 + `audit_log` |
| `GET /api/auth/me` | 로그인 | `{id, username, displayName, role, roleName, isAdmin, canOperate, allowedPages[], groups[], allMacs}` |
| `POST /api/auth/password` | 로그인 | `{currentPassword, newPassword}` 본인 비밀번호 변경(현재 세션 외 타 세션 즉시 만료) |
| `GET /api/settings/retention` | `ADMIN` | 원본 `packet` 보관 기간(`days`, 기본 180, 0=영구) 조회 |
| `PUT /api/settings/retention` | `ADMIN` | `{days}` 보관 기간 저장 + `audit_log` |

### 1.2 사용자 · 그룹 · 권한 · 감사 로그 (`/api/admin`) — `ADMIN` 전용

| 메서드 · 경로 | 설명 |
| --- | --- |
| `GET /api/admin/users` | 사용자 목록 (소속 그룹·잠금 여부·마지막 로그인 포함) |
| `POST /api/admin/users` | 사용자 생성 `{username, password, displayName, role, groupIds[]}` |
| `PATCH /api/admin/users/{id}` | 이름·역할·활성·잠금 해제·소속 그룹 변경 + `audit_log` (마지막 활성 `ADMIN` 강등·비활성 시 `409 LAST_ADMIN`, 역할·활성 변경 시 기존 세션 즉시 종료) |
| `POST /api/admin/users/{id}/reset-password` | 비밀번호 초기화 + 기존 세션 즉시 종료 + `audit_log` |
| `GET /api/admin/groups` | 계층형 센서 그룹 목록 (`parentId`, `deviceCount`, `userCount`) |
| `POST /api/admin/groups` | 그룹 생성 `{parentId?, name, description}` |
| `PATCH /api/admin/groups/{id}` | 그룹 이름·설명·상위 그룹 수정 |
| `DELETE /api/admin/groups/{id}` | 그룹 삭제(장치·패킷은 유지, 매핑만 해제) |
| `GET /api/admin/groups/{id}/devices` | `{assignedMacs[], unassignedMacs[]}` (미배정 신규 MAC 배정 동선) |
| `PUT /api/admin/groups/{id}/devices` | 그룹 소속 MAC 일괄 교체 `{macs[]}` + `audit_log` |
| `GET /api/admin/roles` | 동적 역할 목록(`items`) 및 17개 메뉴·세부 탭 권한 카탈로그(`catalog`) 조회 |
| `POST /api/admin/roles` | 커스텀 역할 생성 `{code, name, description, canOperate, allowedPages[]}` + `audit_log` |
| `PATCH /api/admin/roles/{code}` | 역할 이름·설명·운전 권한·허용 페이지/탭 수정 + 소속 사용자 세션 즉시 반영 + `audit_log` |
| `DELETE /api/admin/roles/{code}` | 커스텀 역할 삭제 (시스템 역할·할당 사용자 보유 시 거절) + `audit_log` |
| `GET /api/admin/audit-logs` | 감사 로그 페이지 조회 (`?userId=&mac=&action=&start=&end=&page=&size=`) |

### 1.3 센서 현황 · 평면도 · 알림 (`/api/site`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/site/plans` | 전체 | `ADMIN`: 전체. 그 외: **할당 MAC이 1개 이상 배치된 평면도** + 할당 MAC 배치만 반환 |
| `GET /api/site/status` | 전체 | 진동(ISO 20816-3) + 초음파(AI 추론) 통합 상태, 요약 카운트, 수신 연결 배지(`receiver`) 포함 |
| `GET /api/site/events` | 전체 | 최근 상태 변화 알림 목록 (할당 MAC만, `?includeAcked=false&limit=100&mac=`, `mac` 지정 시 플로팅 카드용 개별 센서 이력 반환, 비허용 MAC은 빈 목록) |
| `POST /api/site/events/ack` | `ADMIN`, `OPERATOR` | `{ids[], note?}` 또는 `{all: true, note?}` — `OPERATOR`는 할당 MAC 알림만 확인, 선택적 조치 메모(`ack_note`) 저장 |
| `POST /api/site/plans` | `ADMIN` | 평면도 추가 (multipart 15MB 청크 제한) |
| `GET /api/site/plans/{id}/image` | 전체 | **ID 기반 평면도 이미지 서빙.** 비관리자는 허용 평면도인지 검증(미허용 시 `403`). SVG는 `nosniff` + `CSP: default-src 'none'; sandbox` |
| `PUT /api/site/plans/{id}/image` | `ADMIN` | 평면도 이미지 교체 (15MB 제한) |
| `PATCH /api/site/plans/{id}` | `ADMIN` | 평면도 이름·순서 변경 |
| `DELETE /api/site/plans/{id}` | `ADMIN` | 평면도 삭제 |
| `PUT /api/site/placements` | `ADMIN` | 평면도 센서 배치 일괄 저장(단일 트랜잭션) |

### 1.4 장치 · 표시 · 사진 · 진동 평가 구간 (`/api/devices`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/devices` | 전체 | 장치 목록 (`?named=true&sensorType=&unassigned=false`). `unassigned=true`는 `ADMIN` 전용 |
| `GET /api/devices/{mac}` | 전체 | 장치 상세 프로필(MAC 권한 검증) |
| `PATCH /api/devices/{mac}` | `ADMIN` | 표시 이름·설치 위치·메타(`meta`) 수정 |
| `DELETE /api/devices/{mac}/name` | `ADMIN` | 표시 이름 삭제 (0-패킷 MAC은 배치·상태 포함 정리) |
| `PATCH /api/devices/{mac}/visible` | `ADMIN` | 화면 표시 ON/OFF |
| `PATCH /api/devices/{mac}/kind-view` | `ADMIN` | 진동/초음파 종류별 표시 설정(`kind_view`) 저장 |
| `PUT /api/devices/{mac}/srss-limit` | `ADMIN` | MAC별 진동 평가 구간(양호·주의·위험 mm/s RMS) 저장 |
| `PUT /api/devices/{mac}/active-model` | `ADMIN`, `OPERATOR`(할당 MAC) | `{autoInferEnabled, activeModelId}` 저장 |
| `GET /api/devices/{mac}/photo` | 전체 | **MAC 권한 검증 후** 센서 사진 서빙 (미허용 시 `403`) |
| `PUT /api/devices/{mac}/photo` | `ADMIN` | 센서 사진 업로드 (15MB 제한) |
| `DELETE /api/devices/{mac}/photo` | `ADMIN` | 센서 사진 삭제 |

### 1.5 실시간 수신 모니터 · 다중 MAC 명령 (`/api/monitor`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/monitor/state` | `ADMIN`, `OPERATOR` | `sensor-ingestor` 상태 조회 후 비관리자는 허용 MAC의 칩·retain·`collect_pending`·구조화 로그(`mac==""` 공용 로그 포함)·최신 그래프만 필터링. 진동 최신 그래프는 사용자별 `/api/monitor/view` 옵션으로 `compute-ai` 프레임 API 결과를 캐싱 |
| `GET /api/monitor/view` | `ADMIN`, `OPERATOR` | 사용자별 실시간 진동 그래프 변환 옵션 조회 (`app_setting` `monitor_view.{userId}`) |
| `POST /api/monitor/view` | `ADMIN`, `OPERATOR` | `{options}` — 실시간 진동 그래프 단위·창·필터·보정·PSD·로그 축 옵션 저장 (빈 객체 시 기본값) |
| `POST /api/monitor/connect` | `ADMIN` | `sensor-ingestor` MQTT 연결 위임 + `audit_log` |
| `POST /api/monitor/disconnect` | `ADMIN` | `sensor-ingestor` MQTT 해제 위임 + `audit_log` |
| `POST /api/monitor/logs/clear` | `ADMIN` | 수신 로그 초기화 |
| `POST /api/monitor/command` | `ADMIN`, `OPERATOR` | `{action, macs[], sensorType, ...}` — **진동·초음파 모두 최대 100대 다중 MAC 지원** (`apply`/`start`/`stop`/`query`/`clear`/`raw` 원문 JSON 전송). `macs` 중 권한 없는 MAC이 1대라도 있으면 전체 `403`. 응답 `[{mac, ok, error}]` + `audit_log` |
| `POST /api/monitor/command/preview` | `ADMIN`, `OPERATOR` | 진동/초음파 전송 JSON 미리보기 및 1024바이트 검증 |
| `POST /api/monitor/fft-check` | `ADMIN`, `OPERATOR` | 수신 모니터 최신 진동 프레임 IFFT 검증 (`compute-ai` 프레임 API `mode="ifft"` 위임) |

### 1.6 데이터 분석 (`/api/analysis`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/analysis/defaults` | 전체 | 분석 기본값(필터·Window·Welch·MEMS 보정/스케일·dB 보정 기본값 포함) |
| `GET /api/analysis/sets` | 전체 | `?mac&sensorType&start&end&source&limit` — 진동/초음파 수신 세트·패킷 목록 조회 (요청 MAC 권한 검증). `ADXL`은 `set_key`로 묶은 `{sets: [{setKey, firstAt, receivedAt, xId, yId, zId, packetIds[], complete}]}`, 그 외 종류는 `{packets: [...]}` |
| `POST /api/analysis/vibration` | 전체 | `{packetIds?, groups?, index?, mode?, options}` — MAC 권한 검증 후 `compute-ai`에 위임해 RAW·필터(차수/폭/LPF자동)·FFT·FFT 평균·다중 패킷 Welch PSD(판정/단계/경고)·`gN`·SRSS/한계선·회전 고조파·IFFT 계산 |
| `POST /api/analysis/vibration/history` | 전체 | `{groups[][], options}` — 세트(MEMS)/패킷(PIEZO)별 Welch PSD 속도 RMS 시간 이력 계산 (최대 500세트) |
| `POST /api/analysis/vibration/export` | 전체 | `{groups[][], options}` — 선택 범위 분석 데이터 ZIP(CSV 4종 + 설정 JSON, `contentBase64`) 생성 + `audit_log`(`ANALYSIS_EXPORT`) |
| `POST /api/analysis/ultrasonic` | 전체 | `{packetIds[]}` — MAC 권한 검증 후 `compute-ai`에 `packetIds` 전달해 M·추정 dB SPL 계산 |
| `GET /api/analysis/ultrasonic-db` | 전체 | 초음파 dB SPL 환산 보정 설정 조회 |
| `PUT /api/analysis/ultrasonic-db` | `ADMIN` | `compute-ai` `validate`로 검증·정규화한 값을 저장 → `ingestor` 설정 리로드 + `compute-ai` 초음파 통계 재집계 트리거 (잘못된 값 `400`) |
| `GET /api/analysis/mems-correction` | 전체 | MEMS 보정 JSON 및 스케일 설정 조회 |
| `PUT /api/analysis/mems-correction` | `ADMIN` | `{correction?, gPerLsb?}` — 둘 다 `compute-ai` `validate`로 검증한 뒤에만 저장(하나라도 잘못되면 아무것도 저장 안 함, `400`) |

### 1.7 진단모델 · 학습 · 추론 테스트 (`/api/models`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/models/status` | 전체 | AI 서버 상태, 전역 자동 추론 ON/OFF, 기본 모델 정보, **현재 진행 중인 학습 작업(`job`)** 포함 |
| `PUT /api/models/auto-infer` | `ADMIN` | 전역 실시간 자동 추론 ON/OFF |
| `GET /api/models/packets` | 전체 | 초음파 패킷 목록 (`?mac&start&end&analyzed&anomaly&scoreMin&scoreMax&trainOf&manualModel&page&size&ids=1`, `trainOf`로 특정 모델 학습 패킷 필터링, `ids=1`이면 최대 5,000건 ID 반환) |
| `GET /api/models/packets/{packetId}` | 전체 | 단건 패킷 스펙트럼·추론 이력 (MAC 권한 검증 후 `compute-ai` 위임) |
| `GET /api/models` | 전체 | 모델 목록 (공용 `default` + 할당 MAC 전용 모델) |
| `GET /api/models/{id}` | 전체 | 모델 상세(학습값·파일 상태·검증 점수 분포·적용 센서 수, MAC 권한 검증) |
| `GET /api/models/{id}/packets` | 전체 | 모델 학습에 사용한 패킷 ID·시각 목록 (MAC 권한 검증) |
| `POST /api/models/train` | `ADMIN`, `OPERATOR` | 학습 시작(`202 Accepted`, 5~500건, 1건 동시 제한) → `ai_model` INSERT(`file_key=m_<uuid32>`) 후 `compute-ai` 비동기 위임 + `audit_log` |
| `GET /api/models/train/{id}` | `ADMIN`, `OPERATOR` | 학습 진행 상태(`ai_model` DB + `compute-ai` 경과 시간) |
| `POST /api/models/train/{id}/cancel` | `ADMIN`, `OPERATOR` | 학습 중지 → `compute-ai` 취소 호출 + `audit_log` |
| `PATCH /api/models/{id}/name` | `ADMIN`, `OPERATOR` | 전용 모델 이름 변경 (기본 모델 불가) |
| `PATCH /api/models/{id}/threshold` | `ADMIN` / `OPERATOR` | 임계치(`> 0`) 변경 (기본 모델 임계치는 `ADMIN` 전용) + `audit_log` |
| `DELETE /api/models/{id}` | `ADMIN`, `OPERATOR` | `status='training'`이면 **`409 Conflict`**. DB 행 먼저 삭제(연관 `ai_infer.model_id`는 `SET NULL`로 이력 보존) → `compute-ai` 파일 삭제 위임(실패 시 경고 로그, 기동 시 고아 정리) + `audit_log` |
| `POST /api/models/infer` | `ADMIN`, `OPERATOR` | `{modelId, packetId}` 수동 테스트 추론(`source='manual'`) → MAC 권한 검증 후 `compute-ai` 위임(`compute-ai`가 `ai_infer` 직접 INSERT) |
| `GET /api/models/history` | 전체 | 추론 이력 페이지 조회 (할당 MAC 필터, 삭제 모델은 `model_name` 사본 표시) |
| `POST /api/models/history/delete` | `ADMIN`, `OPERATOR` | 수동(`source='manual'`) 테스트 이력 삭제 (할당 MAC만) |

### 1.8 통합 통계 · CSV 가져오기 (`/api/stats`, `/api/import`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/stats/status` | 전체 | 진동·초음파 통계 마지막 집계 시각, 재계산 진행 여부 |
| `GET /api/stats/vibration` | 전체 | 진동 SRSS(ISO 20816-3) 기간별 대시보드 (할당 MAC 필터) |
| `GET /api/stats/ultrasonic` | 전체 | 초음파 피크/바닥/돌출/ΔdB 기간별 대시보드 (할당 MAC 필터) |
| `GET /api/stats/ultrasonic/baseline` | 전체 | 초음파 ΔdB 기준 기간 설정 조회 |
| `PUT /api/stats/ultrasonic/baseline` | `ADMIN`, `OPERATOR` | 초음파 ΔdB 기준 기간 일수(`ADMIN`) 또는 센서별 초기화(`OPERATOR` 할당 MAC) |
| `GET /api/stats/vibration/profiles` | 전체 | 진동 통계 계산 기준(`stat_profile`) 이력·활성 버전 조회 |
| `POST /api/stats/vibration/profiles` | `ADMIN` | `{settings, note}` — `compute-ai` `validate` 통과 시 새 버전 INSERT + 즉시 활성화(단일 트랜잭션) 후 진동 재집계 트리거 → `201`. 재집계 진행 중이면 `409 STATS_REBUILDING`. 재집계가 끝나기 전 대시보드는 새 버전 행이 없는 기간을 비워 보여 준다 |
| `POST /api/stats/rebuild` | `ADMIN` | `{target: "vibration" \| "ultrasonic" \| "all"}` → `compute-ai` 재집계 트리거 |
| `GET /api/import/csv/status` | `ADMIN` | CSV 일괄 가져오기 진행 상태 |
| `POST /api/import/csv` | `ADMIN` | 누적 CSV(`source='csv'`) DB 가져오기 시작 (`ingestor` 단일 쓰기 큐 경유) |

> **제외 범위:** 기존 `web_db`의 로컬 CSV/JSON 파일 분석·MQTT 파형 발생기(`/generator`, `/api/generator/*`)는 통합 운영 플랫폼에서 제외하고 개발·시험용 별도 Python 도구로 유지한다. DB 기반 데이터 분석(`/studio`)은 `/analysis`로 완전 이식했다.

---

## Part 2. 내부 HTTP API (Docker 내부망 전용 · `X-Internal-Token` 필수)

Spring은 **모델 디렉터리 경로(`/data/models`)를 알지 못하며**, DB 저장 패킷 계산·추론·학습에는 `packetIds` / `modelId`만 전달한다.

### 2.1 `spring-api` → `sensor-compute-ai` (`http://compute-ai:8000`)

| 메서드 · 경로 | 타임아웃 | 요청 / 응답 계약 |
| --- | :---: | --- |
| `GET /health/live` | 3초 | `200 {ok: true}` |
| `GET /health/ready` | 4초 | `200` / `503` `{ok, role, db_ok, infer_workers: {alive, total}, train_workers: {alive, total}, active_train}` |
| `POST /internal/compute/vibration` | 45초 | 요청 `{packetIds?, groups[][], index?, mode?, options}` → DB에서 HEX 조회·디코드 후 RAW/FFT/평균/다중 PSD(판정·단계)/`gN`/SRSS/한계선/회전후보/계산식/IFFT JSON 반환 |
| `POST /internal/compute/vibration-history` | 90초 | 요청 `{groups[][], options}` → 세트(MEMS)/패킷(PIEZO)별 Welch PSD 속도 RMS 시간 이력 반환 |
| `POST /internal/compute/vibration-export` | 120초 | 요청 `{groups[][], options}` → CSV 4종 + 설정 JSON ZIP 생성 후 `{filename, contentBase64, size, good, ...}` 반환 |
| `POST /internal/compute/vibration-frame` | 10초 | **수신 모니터·`fft-check` 전용.** 요청 `{device, sensorType, frames[], mode?, options}` → DB 저장 MEMS 보정·장치별 SRSS 한계 반영(DB 순단 시 기본값 폴백) 후 RAW/FFT/PSD/IFFT JSON 반환 |
| `POST /internal/compute/ultrasonic` | 10초 | 요청 `{packetIds[]}` → DB에서 HEX·`ultrasonic_db` 조회 후 `{items: [{packetId, freqKhz, magnitude, dbSpl, info}]}` 반환 |
| `GET /internal/compute/defaults` | 5초 | **계산 기본값의 단일 출처.** `{analysis, mems{correction, g_per_lsb, factoryCorrection, factoryGPerLsb}, ultrasonicDb{config, factory, formula, unit}, statProfile{defaults, summary, windows, segments}, options}` — Spring `/api/analysis/defaults`가 그대로 전달 |
| `POST /internal/compute/validate` | 5초 | 요청 `{kind: "mems_correction" \| "mems_lsb_scale" \| "ultrasonic_db" \| "stat_profile", value}` → `200 {ok, kind, value(정규화), summary\|formula}` / `400 {detail}`. Spring은 정규화된 `value`만 `app_setting`·`stat_profile`에 저장(검증 규칙을 Java에 중복 구현하지 않음) |
| `POST /internal/ai/infer` | 60초 | 요청 `{modelId, packetId, createdBy}` → DB에서 `file_key`·HEX 조회, `/data/models` 모델로 추론 후 **`compute-ai`가 `ai_infer(source='manual')` 직접 INSERT** → `{ok, inferId, score, threshold, anomaly}` 반환 |
| `POST /internal/ai/train` | 5초 | 요청 `{modelId, packetIds[], params}` → 큐 등록 후 즉시 **`202 {ok: true, accepted: true}`** 반환. 완료·실패·취소 결과는 **`compute-ai`가 `ai_model`에 직접 기록** |
| `POST /internal/ai/train/{modelId}/cancel` | 10초 | 진행 중 학습 워커 강제 종료 + 임시/모델 파일 정리 + `ai_model.status='canceled'` 갱신 |
| `DELETE /internal/ai/models/{fileKey}` | 10초 | `/data/models`의 `{fileKey}.ckpt`, `{fileKey}_prototype.npy`, `.tmp` 삭제(실패 시 로그만, 기동 시 DB에 없는 고아 파일 일괄 정리) |
| `GET /internal/stats/status` | 4초 | 통계 재집계 진행 여부 `{rebuilding, rebuild_target, ...}` (Spring `/api/stats/status` 및 `/api/stats/vibration/profiles` 저장 전 충돌 확인용) |
| `POST /internal/stats/rebuild` | 5초 | 요청 `{target: "vibration" \| "ultrasonic" \| "all"}` → 비동기 재집계 시작 (`202`, 진행 중이면 `409`) |

### 2.2 `spring-api` → `sensor-ingestor` (`http://ingestor:8100`)

| 메서드 · 경로 | 타임아웃 | 요청 / 응답 계약 |
| --- | :---: | --- |
| `GET /health/live` | 3초 | `200 {ok: true}` |
| `GET /health/ready` | 4초 | `{ok, mqtt_connected, mqtt_active, db_ok, spool_pending_files, csv_saved, csv_errors, packets_quarantined, ...}` — **`ok`는 쓰기 스레드 생존 기준**(DB 순단 중에도 스풀 저장·모니터 제공이 가능하므로 `200` + `db_ok=false`). DB에 새로 접속하지 않고 쓰기 스레드 상태를 반환 |
| `GET /internal/ingestor/state?device=MAC` | 5초 | 연결 상태, `devices`, `arrivals`, `configs`, `retain_state`, `collect_pending`, 구조화 로그 `logs: [{at, mac, level, text}]`, 최신 프레임(초음파는 `numpy` 계산 완료 M·dB 포함, 진동은 `latest_frame` HEX 포함) |
| `POST /internal/ingestor/connect` | 12초 | `{host, port, topic, qos, csv_enabled}` → MQTT 연결 + `app_setting.mqtt` 저장 |
| `POST /internal/ingestor/disconnect` | 5초 | MQTT 연결 해제 + CSV 세션 닫기 |
| `POST /internal/ingestor/logs/clear` | 5초 | 메모리 로그 버퍼 초기화 |
| `POST /internal/ingestor/command` | **18초 (고정)** | `{action, macs[], payload, retain}` — **최대 100대 전체 MAC에 `publish()`를 먼저 병렬 송신 후 단일 15초 마감 내 모든 PUBACK 동시 대기** → `[{mac, ok, error}]` 반환 |
| `POST /internal/ingestor/command/preview` | 5초 | 1.5 `command/preview` 위임. `{sensorType, ...}` → `{payload, bytes, note}` (1024바이트 검증, 전송 안 함) |
| `POST /internal/ingestor/reload-config` | 5초 | `app_setting.ultrasonic_db` 변경 시 `ingestor`의 dB 보정 캐시 즉시 갱신 |
| `GET /internal/ingestor/import/csv/status` | 5초 | 1.8 CSV 가져오기 진행 상태 `{running, phase, done, total, result: {saved, duplicates, rejected, skipped, ...}, error}` |
| `POST /internal/ingestor/import/csv` | 5초 | `/data/csv` 누적 CSV 가져오기 시작(단일 쓰기 큐 경유). 진행 중이면 `409` |
