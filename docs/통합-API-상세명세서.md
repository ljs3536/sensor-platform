# 통합 센서 플랫폼 API 상세 명세서

> **기준:** [통합-아키텍처-설계안.md](통합-아키텍처-설계안.md) · [통합-DB-DDL-설계서.md](통합-DB-DDL-설계서.md)  
> **Excel 명세서:** [통합-API-상세명세서.xlsx](통합-API-상세명세서.xlsx)  
> - **Part 1 (외부 REST + WebSocket API):** `React + Vite SPA` ↔ `spring-api` (유일한 외부 진입점, HttpOnly JDBC 세션 + CSRF)  
> - **Part 2 (내부 HTTP API):** `spring-api` ↔ `sensor-ai` (순수 AI · DB 미접근) / `sensor-ingestor` (순수 수집·명령·메타 푸시), Docker 내부망 전용 `X-Internal-Token` 필수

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
| `400` | 입력값 검증 실패 (임계치 `<= 0`, 잘못된 포트/기간/파라미터/제외 규칙/전처리 옵션 등) |
| `401` | 미로그인 또는 세션 만료 → React가 `/login`으로 이동 |
| `403` | 역할·페이지 권한 부족(`FORBIDDEN_ROLE`), 관리 범위 밖 사용자·그룹·평면도 또는 내 권한보다 큰 역할 지정(`FORBIDDEN_SCOPE`), CSRF 실패(`CSRF_INVALID`), 할당되지 않은 MAC 접근(`FORBIDDEN_MAC`, 다중 MAC 중 1대라도 비허용 시 전체 거절) |
| `404` | 리소스 없음 |
| `409` | 이름 중복, 동시 학습 충돌, 학습 중(`training`) 모델 삭제 시도, 통계 재집계 충돌(`STATS_REBUILDING`) |
| `502` / `503` | 내부 `sensor-ai` 또는 `sensor-ingestor` 장애·타임아웃 |

### 0.2 HTTP 메서드 · 보안 · WebSocket 규약
- **메서드 규칙:** 부분 수정 `PATCH`, 전체 교체 `PUT`, 생성/액션 `POST`, 삭제 `DELETE`.
- **세션·CSRF:** `JSESSIONID` (`HttpOnly; SameSite=Lax`, HTTPS 시 `Secure`) + `XSRF-TOKEN` 쿠키 / `X-XSRF-TOKEN` 헤더.
- **동적 역할·세부 탭 권한 강제:** `app_role_page`(역할별 허용 키: 메뉴·세부 탭 12개 + 관리자 탭 6개)에 따라 React가 메뉴/탭을 필터링하고, 백엔드 `PagePermissionInterceptor`가 미허용 API 호출을 `403 FORBIDDEN_ROLE`로 차단한다.
- **두 축의 권한:** 화면(메뉴·탭)과 조작 허용(`can_operate`)은 역할이 정하고, 어떤 센서를 다루는지는 센서 그룹이 정한다(소속 그룹 + 하위 그룹의 MAC). 장치·현황·수신 모니터·데이터 분석·진단모델·통계는 모두 이 허용 MAC으로 거른다. `ADMIN`만 전체 센서를 본다.
- **실시간 WebSocket (`/ws/monitor`):** 핸드셰이크 시 `JSESSIONID` 세션, `monitor` 페이지 권한, `AccessControlService.allowedMacs`를 바인딩해 허용된 MAC의 이벤트만 전송한다.
- **헬스체크 분리(K8s Probe 호환):** 모든 서비스는 `/health/live`(생존)와 `/health/ready`(준비)를 제공한다.

---

## Part 1. 외부 REST & WebSocket API (`React SPA ↔ spring-api`)

### 1.1 헬스 · 인증 · 시스템 설정 (`/api/health`, `/api/auth`, `/api/settings`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/health/live` | 공개 | Spring 프로세스 생존 확인 (`200 {ok: true}`, DB 미조회) |
| `GET /api/health/ready` | 공개 | MariaDB 연결 포함 준비 상태 확인 (`200` / `503`) |
| `GET /api/auth/csrf` | 공개 | CSRF 토큰 발급 및 `XSRF-TOKEN` 쿠키 초기화 (`{token, headerName}`) |
| `POST /api/auth/login` | 공개 | `{username, password}` 로그인. 5회 연속 실패 시 15분 잠금 + `audit_log` |
| `POST /api/auth/logout` | 로그인 | 세션 무효화 + `audit_log` + 이 세션의 수신 모니터 WebSocket 즉시 종료(`4401`, 같은 사용자의 다른 로그인 세션은 유지) |
| `GET /api/auth/me` | 로그인 | `{id, username, displayName, role, roleName, isAdmin, canOperate, allowedPages[], groups[], allMacs}` |
| `POST /api/auth/password` | 로그인 | `{currentPassword, newPassword}` 본인 비밀번호 변경(현재 세션 외 타 세션 즉시 만료). 화면: 내 계정(`/account`, 로그인 사용자 누구나) |
| `GET /api/settings/retention` | `admin.data` | 원본 `packet` 보관 기간(`days`, 기본 180, 0=영구) 조회 |
| `PUT /api/settings/retention` | `admin.data` | `{days}` 보관 기간 저장 + `audit_log` |

### 1.2 사용자 · 그룹 · 권한 · 감사 로그 (`/api/admin`)

관리자 메뉴의 탭마다 권한 키가 있다. `ADMIN`은 전체를 다루고, 그 외 사용자는 **관리 범위**(소속 그룹 + 하위 그룹) 안에서만 동작한다. 범위 밖이면 `403 FORBIDDEN_SCOPE`.

- **역할 상승 방지:** 내 권한보다 큰 역할(허용 키가 내 키의 부분집합이 아니거나, 내게 없는 조작 허용이 있거나, `ADMIN`)은 만들거나 줄 수 없고, 그런 역할의 사용자는 고칠 수 없다.
- **자기 자신:** 표시 이름만 바꿀 수 있다(역할·활성·소속 그룹 변경은 `403`).

| 메서드 · 경로 | 권한 키 | 설명 |
| --- | :---: | --- |
| `GET /api/admin/users` | `admin.users` | 사용자 목록 (소속 그룹·잠금 여부·마지막 로그인 포함). 비관리자: 자신 + 관리할 수 있는 사용자(소속 그룹이 모두 범위 안이고 역할이 내 권한 안) |
| `POST /api/admin/users` | `admin.users` | 사용자 생성 `{username, password, displayName, role, groupIds[]}`. 비관리자: 그룹은 범위 안, 역할은 내 권한 안 |
| `PATCH /api/admin/users/{id}` | `admin.users` | 이름·역할·활성·잠금 해제·소속 그룹 변경 + `audit_log` (마지막 활성 `ADMIN` 보호 `409 LAST_ADMIN`, 역할·활성 변경 시 기존 세션 즉시 종료) |
| `POST /api/admin/users/{id}/reset-password` | `admin.users` | 비밀번호 초기화 + 기존 세션 즉시 종료 + `audit_log` |
| `GET /api/admin/groups` | `admin.groups`, `admin.users`, `admin.plan`, `settings.devices` 중 하나 | 계층형 센서 그룹 목록 (`parentId`, `deviceCount`, `userCount`). 비관리자: 범위 안 그룹만 |
| `POST /api/admin/groups` | `admin.groups` | 그룹 생성 `{parentId?, name, description}`. 비관리자: 범위 안 그룹 아래에만(최상위 불가) |
| `PATCH /api/admin/groups/{id}` | `admin.groups` | 그룹 이름·설명·상위 그룹 수정 (순환 참조 차단). 비관리자: 소속 그룹 자체는 수정 불가, 하위 그룹만 |
| `DELETE /api/admin/groups/{id}` | `admin.groups` | 그룹 삭제(장치·패킷은 유지, 매핑만 해제). 비관리자: 하위 그룹만, 하위 그룹이 있으면 `409 GROUP_HAS_CHILDREN` |
| `GET /api/admin/groups/{id}/devices` | `admin.groups` | `{parentId, assignedMacs[], candidateMacs[], unassignedMacs[]}`. 하위 그룹의 배정 후보(`candidateMacs`)는 상위 그룹에 직접 배정된 MAC |
| `PUT /api/admin/groups/{id}/devices` | `admin.groups` | 그룹 소속 MAC 일괄 교체 `{macs[]}` + `audit_log`. 트리 규칙은 아래 |
| `GET /api/admin/roles` | `admin.roles` 또는 `admin.users` | 동적 역할 목록(`items`) 및 권한 카탈로그(`catalog`, 메뉴·탭 12개 + 관리자 탭 6개) 조회 |
| `POST /api/admin/roles` | `admin.roles` | 커스텀 역할 생성 `{code, name, description, canOperate, allowedPages[]}` + `audit_log`. 비관리자: 내 권한 안에서만 |
| `PATCH /api/admin/roles/{code}` | `admin.roles` | 역할 수정 + 캐시 즉시 무효화 + `audit_log`. 비관리자: 기본 역할·자기 역할·나보다 큰 역할은 수정 불가 |
| `DELETE /api/admin/roles/{code}` | `admin.roles` | 커스텀 역할 삭제 (시스템 역할·할당 사용자 보유 시 거절) + `audit_log` |
| `GET /api/admin/audit-logs` | `admin.audit` | 감사 로그 페이지 조회 (`?userId=&mac=&action=&start=&end=&page=&size=`). 비관리자: 범위 안 사용자의 기록 + 볼 수 있는 센서가 대상인 기록 |
| `GET /api/admin/quarantine` | `admin.data` | ingestor 격리 파일 현황 읽기 전용 조회 (`?limit=` 최근 레코드 수, 기본 20·최대 100) → `{total, bytes, byOp, files[], recent[], sinceStart, dir, retentionDays}`. ingestor 응답 없음 `503 UPSTREAM_ERROR` |

**센서 그룹 트리 배정 규칙** (`PUT /api/admin/groups/{id}/devices`)
- 최상위 그룹은 전체 센서(비관리자는 볼 수 있는 센서 + 어느 그룹에도 없는 센서)에서 고른다.
- 하위 그룹은 상위 그룹에 직접 배정된 센서나 미배정 센서만 넣을 수 있다. 다른 그룹(형제 그룹 등)의 센서는 `400`이다. 그 그룹에서 먼저 빼서 상위로 돌린 뒤 넣는다.
- 하위 그룹에 넣은 센서는 조상 그룹들의 직접 배정에서 빠진다. 조상 그룹 사용자는 하위 그룹을 통해 계속 본다. 트리 한 갈래에서 센서는 한 곳에만 있다.
- 하위 그룹에서 뺀 센서는 바로 위 그룹으로 돌아간다(조상 그룹 범위에서 사라지지 않게).

### 1.3 센서 현황 · 평면도 · 알림 (`/api/site`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/site/plans` | `site` 또는 `admin.plan` | `ADMIN`: 전체. 그 외: **관리 그룹이 내 범위 안인 평면도 + 할당 MAC이 1개 이상 배치된 평면도** + 할당 MAC 배치만 반환. 각 평면도에 `groupId`(관리 그룹, `null`=전사)와 `editable` 포함. `?edit=true`(평면도 배치 화면, `admin.plan` 필요)는 전사 평면도도 포함 |
| `GET /api/site/status` | 전체 | 진동(ISO 20816-3 SRSS + **진동 AI 이중 알람**) + 초음파(AI 추론) 통합 상태, 요약 카운트, 수신 연결 배지(`receiver`), **감시 작업 생존 상태(`watcherHealth: {alive, lastCheckedAt, staleSeconds, status}`)** 포함 |
| `GET /api/site/events` | 전체 | 최근 상태 변화 알림 목록 (할당 MAC만, `?includeAcked=false&limit=100&mac=`, 비허용 MAC은 빈 목록) |
| `POST /api/site/events/ack` | `ADMIN`, `OPERATOR` | `{ids[], note?}` 또는 `{all: true, note?}` — 할당 MAC 알림 확인 및 조치 메모(`ack_note`) 저장 |
| `POST /api/site/plans` | `admin.plan` | 평면도 추가 (multipart 15MB 제한, 매직 바이트 검증, `groupId` 관리 그룹). 비관리자는 범위 안 그룹 필수, 전사 평면도는 `ADMIN`만 |
| `GET /api/site/plans/{id}/image` | 전체 | ID 기반 평면도 이미지 서빙 (권한 검증, SVG는 `nosniff` + `CSP: default-src 'none'; sandbox`) |
| `PUT /api/site/plans/{id}/image` | `admin.plan` + 편집 가능 | 평면도 이미지 교체 (15MB 제한) |
| `PATCH /api/site/plans/{id}` | `admin.plan` + 편집 가능 | 평면도 이름·순서·관리 그룹(`groupId`, `0`=전사) 변경 |
| `DELETE /api/site/plans/{id}` | `admin.plan` + 편집 가능 | 평면도 삭제. 비관리자는 다른 그룹 센서가 놓여 있으면 거절 |
| `PUT /api/site/placements` | `admin.plan` | 평면도 센서 배치 일괄 저장(단일 트랜잭션). 비관리자는 볼 수 있는 센서만, 배치 화면에 보이는 평면도에만 저장하고 다른 그룹 센서 배치는 그대로 둔다 |

**평면도 편집 가능 여부:** 전사 평면도(관리 그룹 없음)는 `ADMIN`만, 그룹 평면도는 그 그룹을 관리 범위에 둔 `admin.plan` 권한자가 이름·이미지·관리 그룹 변경·삭제를 할 수 있다. 처음부터 있던 평면도는 모두 전사 평면도이며, 부서에 맡기려면 `ADMIN`이 관리 그룹을 지정한다.

### 1.4 장치 · 표시 · 사진 · 진동 평가 구간 · 센서 이동 초기화 (`/api/devices`)

**장치 수정** = `settings.devices`(장치 관리) + 조작 허용(`can_operate`) + 대상 MAC이 내 허용 MAC. 기능별 키는 따로 없다. `ADMIN`은 전체 센서. `GET /api/devices?unassigned=true`(미배정 센서 목록)는 장치 관리 + 조작 허용이 필요하다.

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/devices` | 전체 | 장치 목록 (`?named=true&sensorType=&unassigned=false`). 도메인별 활성 모델(`activeModels: {ultrasonic, vibration}`) 및 제외 규칙 수(`exclusionCount`) 포함 |
| `GET /api/devices/{mac}` | 전체 | 장치 상세 프로필 (MAC 권한 검증) |
| `PATCH /api/devices/{mac}` | 장치 수정 | 센서 등록·표시 이름·설치 위치·메타(`meta`) 수정. `groupId`: 어느 그룹에도 없는 센서를 등록할 때 넣을 그룹(비관리자 필수, 범위 안). 다른 그룹에 배정된 센서는 `403` |
| `DELETE /api/devices/{mac}/name` | 장치 수정 | 표시 이름 삭제 (0-패킷 MAC은 배치·상태 포함 정리) |
| `PATCH /api/devices/{mac}/visible` | 장치 수정 | 화면 표시 ON/OFF |
| `PATCH /api/devices/{mac}/kind-view` | 장치 수정 | 진동/초음파 종류별 표시 설정(`kind_view`) 저장 |
| `PUT /api/devices/{mac}/srss-limit` | 장치 수정 | MAC별 진동 평가 구간(양호·주의·위험 mm/s RMS) 저장 |
| `PUT /api/devices/{mac}/active-model` | `ADMIN`, `OPERATOR`(할당 MAC) | `{sensorDomain?: "ultrasonic" \| "vibration", autoInferEnabled?, activeModelId}` — `device_active_model` 갱신 (`activeModelId=null` 시 해당 도메인 기본 모델 복귀) |
| `POST /api/devices/{mac}/stats-reset` | `ADMIN`, `OPERATOR`(할당 MAC, `settings.devices` 권한) | **센서 이동 초기화:** `{endAt?, memo?}` → `stat_exclusion(scope='range', start_at=NULL, end_at=기준시각, reason='relocated')` 등록 + 해당 MAC 영향 버킷 부분 재집계 + `audit_log` |
| `GET /api/devices/{mac}/photo` | 전체 | MAC 권한 검증 후 센서 사진 서빙 (미허용 시 `403`) |
| `PUT /api/devices/{mac}/photo` | 장치 수정 | 센서 사진 업로드 (15MB 제한) |
| `DELETE /api/devices/{mac}/photo` | 장치 수정 | 센서 사진 삭제 |

### 1.5 실시간 수신 모니터 · WebSocket · 다중 MAC 명령 (`/api/monitor`, `/ws/monitor`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `WS /ws/monitor` | `ADMIN`, `OPERATOR` | **실시간 모니터 WebSocket 허브.** 핸드셰이크 시 같은 오리진·로그인 세션·(`ADMIN` 또는 `OPERATOR` + `monitor` 페이지 권한) 확인 후 허용 MAC 바인딩. **클라이언트→서버:** `subscribe {mac}`(허용 밖 MAC은 `{"type":"error","code":"FORBIDDEN_MAC"}`), `view`(서버에 저장된 사용자별 분석 옵션으로 그래프 재계산 요청), `ping`→`pong`. **서버→클라이언트:** `state`(`GET /api/monitor/state`와 같은 전체 상태 — 접속·구독·브로커/설정 변경 시와 15초마다, 최소 1초 간격), `events`(MAC 칩 요약+로그 묶음, 세션별 250ms 단위), `graph`(구독 MAC의 그래프 필드만), `unavailable`(ingestor 응답 없음). 세션별 송신 버퍼 512KB를 넘으면 그 메시지를 버림. 허용 MAC은 30초, HTTP 세션은 60초마다 다시 확인하고, 권한·세션 변경·로그아웃(`AccessChangedEvent`)은 다음 250ms 회차에 즉시 반영: 세션 없음 `4401`, `monitor` 권한 회수 `4403`으로 종료 |
| `GET /api/monitor/state` | `ADMIN`, `OPERATOR` | WS 초기/폴백용 상태 스냅샷 조회 (허용 MAC 필터링 + 선택 MAC Java DSP/dB 그래프 포함) |
| `GET /api/monitor/view` | `ADMIN`, `OPERATOR` | 사용자별 실시간 진동 그래프 변환 옵션 조회 (`app_setting` `monitor_view.{userId}`) |
| `POST /api/monitor/view` | `ADMIN`, `OPERATOR` | `{options}` — 실시간 진동 그래프 단위·창·필터·보정·PSD·로그 축 옵션 저장 (Java 검증) |
| `POST /api/monitor/connect` | `ADMIN` | `sensor-ingestor` MQTT 연결 위임 + `audit_log` |
| `POST /api/monitor/disconnect` | `ADMIN` | `sensor-ingestor` MQTT 해제 위임 + `audit_log` |
| `POST /api/monitor/logs/clear` | `ADMIN` | 수신 로그 초기화 |
| `POST /api/monitor/command` | `ADMIN`, `OPERATOR` | `{action, macs[], sensorType, ...}` — 진동·초음파 최대 100대 다중 MAC (`apply`/`start`/`stop`/`query`/`clear`/`raw`). 1대라도 비허용 시 `403`. 응답 `[{mac, ok, error}]` + `audit_log` |
| `POST /api/monitor/command/preview` | `ADMIN`, `OPERATOR` | 진동/초음파 전송 JSON 미리보기 및 1024바이트 검증 |
| `POST /api/monitor/fft-check` | `ADMIN`, `OPERATOR` | 수신 모니터 최신 진동 프레임 IFFT 왕복 검증 (**Java DSP 엔진 직접 실행**) |

### 1.6 데이터 분석 (`/api/analysis`) — Java 단일 DSP 엔진 직접 처리

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/analysis/defaults` | 전체 | 분석 기본값(필터·Window·Welch·dB 보정·`stat_profile` 기본값). MEMS 보정/스케일과 PIEZO 환산 계수는 **활성 `stat_profile`** 값 — **Java 단일 출처** |
| `GET /api/analysis/sets` | 전체 | `?mac&sensorType&start&end&source&limit&hideExcluded` — 진동/초음파 수신 세트·패킷 목록 조회 (통계 제외 여부 플래그 `excluded` 포함) |
| `POST /api/analysis/vibration` | 전체 | `{packetIds?, groups?, index?, mode?, options}` — MAC 권한 검증 후 **Java DSP 엔진**으로 RAW·필터·FFT·FFT 평균·다중 패킷 Welch PSD·`gN`·SRSS/한계선·IFFT 계산. 페이지 권한은 `analysis` 외에 `models.data`·`models.infer`도 허용(진동 AI 표본 그래프) |
| `POST /api/analysis/vibration/history` | 전체 | `{groups[][], options}` — 세트(MEMS)/패킷(PIEZO)별 Welch PSD 속도 RMS 시간 이력 계산 (최대 500세트, Java DSP) |
| `POST /api/analysis/vibration/export` | 전체 | `{groups[][], options}` — CSV 4종 + 설정 JSON ZIP(`contentBase64`) 생성 + `audit_log`(`ANALYSIS_EXPORT`) |
| `POST /api/analysis/ultrasonic` | 전체 | `{packetIds[], config?}` — MAC 권한 검증 후 **Java DSP 엔진**으로 M·추정 dB SPL 계산. `config`(`{offset_db, corrections}`)는 이번 계산에만 쓰는 임시 보정이며 저장하지 않음 |
| `GET /api/analysis/ultrasonic-db` | 전체 | 초음파 dB SPL 환산 보정 설정 조회 |
| `PUT /api/analysis/ultrasonic-db` | `ADMIN` | Java 검증·정규화 저장 → `StatsJob` 초음파 통계 재집계 트리거 (Ingestor 리로드 불필요). 재집계 중이면 `409 STATS_REBUILDING` |
| `GET /api/analysis/mems-correction` | 전체 | MEMS 보정 JSON 및 스케일 조회(활성 `stat_profile` 값) |
| `PUT /api/analysis/mems-correction` | `ADMIN` | `{correction?, gPerLsb?}` — 검증 후 활성 `stat_profile`에서 MEMS 값만 바꾼 **새 버전을 만들어 활성화**하고 진동 통계 재집계(`statsRebuildStarted`). 재집계 중이면 `409 STATS_REBUILDING` |

### 1.7 멀티도메인 진단모델 · 학습 · 추론 테스트 (`/api/models`) — 초음파 + 진동

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/models/status` | 전체 | `sensor-ai` 상태(지원 엔진 목록 포함), 도메인별 전역 자동 추론 ON/OFF(`autoInferUltra`, `autoInferVib`), 도메인별 기본 모델 정보, 현재 진행 중인 학습 작업(`job`) |
| `PUT /api/models/auto-infer` | `ADMIN` | `{sensorDomain?: "ultrasonic" \| "vibration", enabled}` — 도메인별 전역 자동 추론 ON/OFF |
| `GET /api/models/packets` | 전체 | 학습·추론 대상 목록 (`?sensorDomain=ultrasonic\|vibration&sensorSubtype=&mac&start&end&analyzed&anomaly&scoreMin&scoreMax&trainOf&manualModel&hideExcluded=true&page&size&ids=1`). 진동 `ADXL`은 `setKey` 단위 3축 완전 세트 반환, `hideExcluded=true` 시 `stat_exclusion` 제외 구간 숨김 |
| `GET /api/models/packets/{packetId}` | 전체 | 단건 패킷(또는 진동 세트) 스펙트럼·추론 이력 (Java DSP 직접 계산) |
| `GET /api/models` | 전체 | 모델 목록 (`?sensorDomain=ultrasonic\|vibration`, 공용 기본 모델 + 할당 MAC 전용 모델, `modelArch`·`preprocessConfig` 포함) |
| `GET /api/models/{id}` | 전체 | 모델 상세(도메인·하위유형·아키텍처·전처리 스냅샷·파일 상태·검증 점수 분포·적용 센서 수) |
| `GET /api/models/{id}/packets` | 전체 | 모델 학습에 사용한 패킷 ID / `setKey`·시각 목록 |
| `POST /api/models/train` | `ADMIN`, `OPERATOR` | `{sensorDomain, sensorSubtype, modelArch, mac, name, packetIds[], setKeys[], params, preprocessConfig?}` — `ai_model` INSERT + `ai_model_packet`(ADXL 3축 전체) 고정 → Java DSP로 특징 배열 추출 → `sensor-ai` 비동기 학습(`202 Accepted`) + `audit_log` |
| `GET /api/models/train/{id}` | `ADMIN`, `OPERATOR` | 학습 진행 상태 (`ai_model` DB + `sensor-ai` 진행률 조회 및 완료 시 DB 자동 반영) |
| `POST /api/models/train/{id}/cancel` | `ADMIN`, `OPERATOR` | 학습 중지 → `sensor-ai` 즉시 취소 호출 → `ai_model.status='canceled'` 갱신 + `audit_log` |
| `PATCH /api/models/{id}/name` | `ADMIN`, `OPERATOR` | 전용 모델 이름 변경 (기본 모델 불가) |
| `PATCH /api/models/{id}/threshold` | `ADMIN` / `OPERATOR` | 임계치(`> 0`) 변경 (기본 모델 임계치는 `ADMIN` 전용) + `audit_log` |
| `DELETE /api/models/{id}` | `ADMIN`, `OPERATOR` | `status='training'`이면 `409 Conflict`. DB 삭제(`device_active_model` CASCADE로 기본 모델 복귀, `ai_infer.model_id` SET NULL 보존) → `sensor-ai` 모델 파일 삭제 위임 + `audit_log` |
| `POST /api/models/infer` | `ADMIN`, `OPERATOR` | `{modelId, packetId?, setKey?}` — MAC 권한 검증 → Java DSP로 `preprocessConfig` 특징 배열 추출 → `sensor-ai` 추론 호출 → **Spring이 `ai_infer(source='manual', detail_json)` 직접 INSERT** |
| `GET /api/models/history` | 전체 | 추론 이력 페이지 조회 (`?sensorDomain=&mac=&source=&page=&size=`, 축별/대역별 기여도 `detailJson` 포함) |
| `POST /api/models/history/delete` | `ADMIN`, `OPERATOR` | 수동(`source='manual'`) 테스트 이력 삭제 (할당 MAC만). `{ids}` 또는 `{mac, modelId?, domain?, all:true}`, `domain`(`ultrasonic`/`vibration`)을 생략하면 구분 없이 삭제 |

### 1.8 통합 통계 · 통계 제외 관리 · CSV 가져오기 (`/api/stats`, `/api/import`)

| 메서드 · 경로 | 권한 | 설명 |
| --- | :---: | --- |
| `GET /api/stats/status` | `stats.*`·`settings.stat`·`settings.mems`·`settings.ultradb` 권한 | 진동·초음파 통계 마지막 집계 시각, 재계산 진행 여부(DB 이름 잠금 `stats_rebuild` 기준) |
| `GET /api/stats/vibration` | 전체 | 진동 SRSS(ISO 20816-3) 기간별 대시보드 (할당 MAC 필터, `stat_exclusion` 반영 결과) |
| `GET /api/stats/ultrasonic` | 전체 | 초음파 피크/바닥/돌출/ΔdB 기간별 대시보드 (할당 MAC 필터, `stat_exclusion` 반영 결과) |
| `GET /api/stats/ultrasonic/baseline` | 전체 | 초음파 ΔdB 기준 기간 설정 조회 |
| `PUT /api/stats/ultrasonic/baseline` | `ADMIN`, `OPERATOR` | 초음파 ΔdB 기준 기간 일수(`ADMIN`) 또는 센서별 초기화(`OPERATOR` 할당 MAC) |
| `GET /api/stats/vibration/profiles` | 전체 | 진동 통계 계산 기준(`stat_profile`) 이력·활성 버전 조회 |
| `POST /api/stats/vibration/profiles` | `ADMIN` | `{settings, note}` — Java 검증 통과 시 새 버전 INSERT + 즉시 활성화 후 `StatsJob` 진동 재집계 트리거 → `201` (재집계 중이면 `409 STATS_REBUILDING`) |
| `POST /api/stats/rebuild` | `ADMIN` | `{target: "vibration" \| "ultrasonic" \| "all"}` → Spring `StatsJob` 비동기 전체 재집계 트리거 (`202` / `409`) |
| `GET /api/stats/exclusions` | 전체 | **통계 제외 규칙 목록 조회:** `?mac=` (할당 MAC 필터, 최신 500건) → `{items, pendingBuckets}` |
| `GET /api/stats/exclusions/packet/{packetId}` | 전체 | **패킷 제외 상태:** 그 패킷을 통계에서 빼고 있는 규칙(기간·단건·세트) → `{packetId, excluded, items}` |
| `POST /api/stats/exclusions` | `ADMIN`, `OPERATOR`(할당 MAC, `stats.*`·`analysis`·`settings.devices` 중 하나) | **통계 제외 규칙 등록:** `{mac, scope: "range"\|"packet"\|"set", startAt?, endAt?, packetId?, setKey?, reason, memo?}` (range는 [startAt, endAt), 하나 이상 필수 · packet은 MAC을 패킷에서 · 대상 없음 400 · 같은 단건/세트 중복 409) → `201 {id, rule, targetPackets, buckets}`, 저장 즉시 영향 `(mac, hour)` 버킷 부분 재계산 트리거 + `audit_log` |
| `DELETE /api/stats/exclusions/{id}` | `ADMIN`, `OPERATOR`(할당 MAC, `stats.*`·`analysis`·`settings.devices` 중 하나) | **통계 제외 규칙 복원·삭제:** 규칙 삭제 후 영향 `(mac, hour)` 버킷 부분 재계산(원본 통계 즉시 복원) + `audit_log` |
| `GET /api/import/csv/status` | `admin.data` | CSV 일괄 가져오기 진행 상태 |
| `POST /api/import/csv` | `admin.data` | 누적 CSV(`source='csv'`) DB 가져오기 시작 (`ingestor` 단일 쓰기 큐 경유) |

---

## Part 2. 내부 HTTP API (Docker 내부망 전용 · `X-Internal-Token` 필수)

> **참고:** 신호처리·통계 계산은 모두 `spring-api` 내부 Java 엔진이 하므로 내부 계산 API는 없다. `sensor-ai`는 DB에 연결하지 않으며 **특징 배열 입력 ↔ 모델 파일/추론 점수 출력**만 처리한다.

### 2.1 `spring-api` → `sensor-ai` (`http://sensor-ai:8000`, 총 7개)

| 메서드 · 경로 | 타임아웃 | 요청 / 응답 계약 |
| --- | :---: | --- |
| `GET /health/live` | 3초 | `200 {ok: true}` |
| `GET /health/ready` | 4초 | `200` / `503` `{ok, engines: ["ultra_cnn_protonet", "vib_protonet", "ultra_hoko", "vib_hoko"], infer_workers: {alive, total}, train_workers: {alive, total}, active_train}` *(DB 무관)* |
| `POST /internal/ai/infer` | 60초 | 요청 `{modelId, fileKey, sensorDomain, modelArch, features[], featureMeta?}` (단건·배치 지원, `float32` 특징 배열 또는 `inputMode="wave"` 옵션) → `{ok, results: [{score, detail}]}` 반환 *(DB 미기록, Spring이 `ai_infer` 기록)* |
| `POST /internal/ai/train` | 15초 | 요청 `{modelId, fileKey, sensorDomain, sensorSubtype, modelArch, features[] \| featuresBase64, params, preprocessConfig}` → 큐 등록 후 즉시 **`202 {ok: true, accepted: true}`** 반환 |
| `GET /internal/ai/train/{modelId}` | 5초 | 학습 진행률 및 완료 결과 조회 `{status: "training"\|"ready"\|"failed"\|"canceled", progress, elapsedSec, scoreMin, scoreMax, scoreMean, threshold, trainScores[], featureMeta, error}` → 완료 시 Spring이 `ai_model`에 반영 |
| `POST /internal/ai/train/{modelId}/cancel` | 10초 | 진행 중 학습 서브프로세스 즉시 `kill` + 임시/모델 파일 정리 → `{ok: true, status: "canceled"}` |
| `DELETE /internal/ai/models/{fileKey}` | 10초 | `/data/models`의 `{fileKey}.ckpt`, `{fileKey}_prototype.npy`, `.tmp` 등 모델 산출물 일괄 삭제 (`default*` 삭제 금지) |

### 2.2 `spring-api` → `sensor-ingestor` (`http://ingestor:8100`, 총 10개)

| 메서드 · 경로 | 타임아웃 | 요청 / 응답 계약 |
| --- | :---: | --- |
| `GET /health/live` | 3초 | `200 {ok: true}` |
| `GET /health/ready` | 4초 | `{ok, mqtt_connected, mqtt_active, db_ok, spool_pending_files, csv_saved, csv_errors, packets_quarantined, push_dropped}` — `ok`는 쓰기 스레드 생존 기준 |
| `GET /internal/ingestor/state?device=MAC` | 5초 | 연결 상태, `devices`, `arrivals`, `configs`, `retain_state`, `collect_pending`, 구조화 로그 `logs[]`, 최신 원시 프레임 메타/HEX *(초음파 dB·다운샘플링은 Spring Java에서 수행)* |
| `POST /internal/ingestor/connect` | 12초 | `{host, port, topic, qos, csv_enabled}` → MQTT 연결 + `app_setting.mqtt` 저장 |
| `POST /internal/ingestor/disconnect` | 5초 | MQTT 연결 해제 + CSV 세션 닫기 |
| `POST /internal/ingestor/logs/clear` | 5초 | 메모리 로그 버퍼 초기화 |
| `POST /internal/ingestor/command` | **18초 (고정)** | `{action, macs[], payload, retain}` — 최대 100대 병렬 `publish()` 후 단일 15초 마감 내 PUBACK 대기 → `[{mac, ok, error}]` |
| `POST /internal/ingestor/command/preview` | 5초 | `{sensorType, ...}` → `{payload, bytes, note}` (1024바이트 검증, 전송 안 함) |
| `GET /internal/ingestor/quarantine` | 10초 | `?limit=1~100` → 격리 파일(`/data/spool/quarantine/quarantine_*.jsonl`) 건수·크기·작업 종류별 건수, 일별 파일 목록, 최근 레코드(긴 문자열은 앞 80자), 자동 삭제 일수 `retentionDays`. 파일은 읽기만 함 |
| `GET /internal/ingestor/import/csv/status` | 5초 | CSV 가져오기 진행 상태 `{running, phase, done, total, result, error}` |
| `POST /internal/ingestor/import/csv` | 5초 | `/data/csv` 누적 CSV 일괄 가져오기 시작 (단일 쓰기 큐 경유, 진행 중 `409`) |

### 2.3 `sensor-ingestor` → `spring-api` (`http://spring-api:8083`, 총 1개)

| 메서드 · 경로 | 타임아웃 | 요청 / 응답 계약 |
| --- | :---: | --- |
| `POST /internal/live/events` | 1초 | **실시간 모니터 이벤트 브리지 (`X-Internal-Token`).** ingestor가 **DB 저장 전, 수신 시점에** 경량 이벤트 배열(최대 200건 묶음)을 비동기 푸시. 종류: `packet {mac, sensorType, axis, seq, battery, at, count, last, messages, graph}`(`graph=true`면 그 MAC의 그래프 원본이 갱신됨 — Spring이 구독 중일 때만 `GET /internal/ingestor/state?device=`로 가져와 변환, 최소 0.7초 간격), `log`, `broker`, `config {mac}`. 크기 제한 큐 1,000건, 실패·타임아웃 시 오래된 것부터 버리고 1/2/5/10초 백오프. 수집·저장에는 영향 없음 |
