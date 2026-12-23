# `backend-spring` 세부 가이드

> **범위**: `backend-spring/` 폴더의 파일별 역할과 주요 클래스·함수·컴포넌트 (Spring Boot + MyBatis + Java DSP + 백그라운드 작업, 현재 코드 기준)  
> **다른 서비스**: [frontend-react-세부-가이드.md](./frontend-react-세부-가이드.md) · [sensor-ai-세부-가이드.md](./sensor-ai-세부-가이드.md) · [sensor-ingestor-세부-가이드.md](./sensor-ingestor-세부-가이드.md)  
> **관련 문서**: 전체 구성은 [README.md](../README.md), 구현 방식은 [개발자-구현-가이드.md](./개발자-구현-가이드.md), 배포 파일(`deploy/`)은 [운영-배포-가이드.md](./운영-배포-가이드.md) 1장

| 항목 | 내용 |
| :--- | :--- |
| 역할 | 외부 REST API, 인증/동적 RBAC, IDOR 차단, MyBatis SQL, React SPA 서빙, **Java DSP 엔진**, **WebSocket 허브**, **백그라운드 작업 5종** |
| 기술 스택 | Java 17, Spring Boot 3, Security 6, Session JDBC, MyBatis, Flyway, Lombok |
| 핵심 소스 수 | Java 229 + XML 9 + SQL 1 (테스트 14) |
| 포트 | `8083` (Docker 호스트 `18083`/`8090`) |

---

## 1. 패키지 구조 (도메인형, 총 229 Java + 9 Mapper XML)

각 업무 도메인은 `controller` · `service` · `service/impl` · `mapper` · `dto` · `vo` · `job` 하위 패키지로 응집됩니다. 서비스는 `XxxService`(인터페이스) + `impl/XxxServiceImpl`(구현체) 쌍으로 구성됩니다.

| 최상위 패키지 | 파일 수 | 담당 영역 |
| :--- | :---: | :--- |
| `SensorPlatformApplication.java` | 1 | 메인 진입점 (`@MapperScan("com.sensorplatform.**.mapper")`, KST 기본 시간대 고정) |
| `common` | 24 | 공용 설정·보안·세션·예외·내부 HTTP 클라이언트·파일 스토리지·공용 DTO·작업 인프라(`JobDatabase`/`JobLock`/`WorkerHeartbeat`/`JobsConfig`) |
| `dsp` | 21 | DB 비의존 순수 Java 신호처리(진동·초음파 디코드·FFT·필터·Welch PSD·SRSS·MEMS·dB SPL·AI 특징 추출) |
| `auth` | 9 | 로그인·로그아웃·CSRF·현재 세션·비밀번호 변경·JDBC 세션 무효화 |
| `user` | 26 | 사용자·계층형 센서 그룹·동적 역할(`app_role`·`app_role_page`)·MAC 접근 제어·관리 범위(`AdminScope`)·권한 변경 이벤트(`AccessChangedEvent`) |
| `system` | 19 | 헬스체크·보관 기간 설정·`app_setting`·감사 로그·원본 보관 삭제 작업(`RetentionJob`)·ingestor 격리 파일 조회 |
| `device` | 12 | 장치 정보·표시 여부·SRSS 임계값·초음파/진동 적용 모델·설치 사진·이름 변경 이벤트(`DeviceNameChangedEvent`) |
| `analysis` | 20 | 과거 데이터 분석·보정 설정·패킷 IDOR 검증·실시간 진동 그래프·CSV 가져오기 |
| `model` | 41 | 초음파/진동 AI 모델 학습·추론·이력(ProtoNet·HOKO)·초음파/진동 자동 추론 작업 |
| `stats` | 24 | 진동/초음파 통계 대시보드·기준 프로파일·통계 제외(`stat_exclusion`)·시간별/부분/전체 집계 작업 |
| `site` | 22 | 현장 평면도·배치·실시간 상태·알림·이중 알람 현장 감시 작업(`SiteWatchJob`)·재판정 요청 이벤트(`SiteRecheckRequested`) |
| `monitor` | 10 | 실시간 수신 모니터·원격 명령·IFFT 검증·WebSocket 허브(`live/`) |

---

## 2. 공용 기반 (`common/`, 24개)

| 파일 경로 (`com/sensorplatform/common/`) | 역할 요약 |
| :--- | :--- |
| `client/InternalApiClient.java` | `sensor-ingestor`·`sensor-ai` 내부 HTTP/1.1 클라이언트(`X-Internal-Token` 자동 주입, 4xx/5xx → `ApiException`, `/health/ready` 프로브) |
| `config/AppProperties.java` | `application.properties`의 `app.*`(내부 URL·토큰·파일 경로·초기 관리자·로그인 잠금) 바인딩 |
| `config/JobProperties.java` | `app.jobs.*`(현장 감시·보관 삭제·통계·자동 추론 주기/스위치/작업 DB 풀 크기) 바인딩 |
| `config/SessionConfig.java` | Spring Session JDBC 커스텀 역직렬화기(`ClassNotFoundException` 등 구 세션 읽기 실패 시 500 대신 안전 무시) |
| `config/SpaWebConfig.java` | React SPA 단일 오리진 서빙(`/assets/**` immutable 캐시, SPA 라우트 → `index.html` no-cache) 및 `PagePermissionInterceptor` 등록 |
| `dto/BaseResponse.java` · `OkResponse.java` · `IdResponse.java` · `ItemsResponse.java` · `PageResponse.java` · `PatchRequest.java` | 공용 응답 래퍼 5종과 PATCH 필드 전송 여부 추적(`mark`/`has`) 부모 클래스 |
| `error/ApiException.java` · `GlobalExceptionHandler.java` | 표준 도메인 예외 및 RFC 7807 `ProblemDetail`(`code` 확장 필드) 전역 변환기 |
| `job/JobDatabase.java` · `JobLock.java` · `WorkerHeartbeat.java` · `JobsConfig.java` | 작업 전용 Hikari 풀, MariaDB `GET_LOCK` 분산 잠금, `worker_heartbeat` 갱신, 백그라운드 스케줄러 6종 등록 |
| `security/SecurityConfig.java` · `AppUserPrincipal.java` · `PagePermissionInterceptor.java` · `InitialAdminSeeder.java` | Spring Security 6 세션+SPA CSRF 필터 체인, 직렬화 인증 주체, `app_role_page` 동적 권한 인터셉터, 초기 ADMIN 시딩 |
| `storage/FileStorage.java` · `LocalFileStorage.java` | 평면도·센서 사진 파일 저장 추상화 및 로컬 구현(15MB 제한, 매직 바이트 검사, 경로 순회 차단, 원자적 이동) |
| `support/Values.java` | 타입 변환·범위 검증·BCrypt 72바이트 검사·MAC 정규화·날짜 경계 보정 공통 유틸리티 |

---

## 3. 순수 Java 신호처리 엔진 (`dsp/`, 21개)

| 파일 (`com/sensorplatform/dsp/`) | 역할 요약 |
| :--- | :--- |
| `Decode.java` · `Packet.java` | ADXL/PIEZO 빅엔디안 `int16` HEX 및 초음파 H 프레임(12B 헤더 + `float32` 320빈) 디코딩·언이스케이프·ADXL 3축 세트 묶기 |
| `Fft.java` · `Np.java` | Radix-2/Bluestein 고속 푸리에 변환 및 NumPy 호환 수치·통계 연산 유틸리티 |
| `SignalProc.java` | 영위상 주파수 영역 필터(HPF/LPF/Notch), 8종 창함수 및 보정계수(ACF/ECF), 단측 FFT, Welch PSD, Parseval SRSS, IFFT 왕복 검증 |
| `Mems.java` · `Limits.java` · `UltrasonicDb.java` | ADXL MEMS `g/LSB`·3구간 감도 응답 보정, ISO 20816-3 Group 2 구간 경계·판정, 초음파 추정 dB SPL 환산 공식 |
| `AnalysisCurves.java` · `VibrationEngine.java` · `AnalysisExport.java` | RAW/FFT/Linear Avg/Welch PSD/3축 합성 `gN`/속도 시간 이력 계산, CSV 4종+JSON ZIP 내보내기, 시간별 SRSS 계산 오케스트레이션 |
| `HourlyStats.java` · `ViewPack.java` | 시간별 진동·초음파 버킷 집계 수식, min-max 피크 보존 다운샘플링(최대 16,384점) |
| `SettingsSchema.java` · `DspSettings.java` | 보정·통계 프로파일 설정 검증 단일 출처(SSOT) 및 기본값 생성 |
| `VibFeatures.java` | 진동 AI 특징 추출기: `vib_protonet`(g 환산 $\log_{10}$ Welch PSD 고정 격자), `vib_hoko`(DC 제거 g 원시 파형), 설비 정지 판정 SRSS 계산 |
| `Opts.java` · `Py.java` · `PyJson.java` · `PyTime.java` · `DspError.java` | 옵션 딥카피/병합, Python 호환 수치·JSON·시간 헬퍼, DSP 도메인 예외 |

---

## 4. 업무 도메인별 구성 (9개 도메인, 178개 Java + 9개 Mapper XML)

| 도메인 | 컨트롤러 (`controller/`) | 서비스 (`service/` + `impl/`) | 매퍼 (`mapper/` + `resources/mapper/`) | 작업 (`job/`) · 지원 | DTO (`dto/`) · VO (`vo/`) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`auth`** (9) | `AuthController` (`/api/auth`) | `AuthService`, `SessionService` | — (`UserGroupMapper`, `SystemMapper` 사용) | — | **DTO(4):** `CsrfResponse`, `LoginRequest`, `MeResponse`, `PasswordChangeRequest` |
| **`user`** (26) | `AdminController` (`/api/admin`), `RoleController` (`/api/admin/roles`) | `AccessControlService`, `GroupAdminService`, `RoleService`, `UserAdminService`, `AdminScope`(관리 범위 record) | `RoleMapper(.xml)`, `UserGroupMapper(.xml)` (`WITH RECURSIVE` 그룹 트리) | **`event/`(1):** `AccessChangedEvent` | **DTO(8):** `GroupDevicesRequest`, `GroupDevicesResponse`, `GroupSaveRequest`, `RoleListResponse`, `RoleSaveRequest`, `RoleSaveResponse`, `UserCreateResponse`, `UserSaveRequest`<br>**VO(4):** `RolePageVO`, `RoleVO`, `SensorGroupVO`, `UserVO` |
| **`system`** (19) | `HealthController` (`/api/health`), `SettingsController` (`/api/settings`), `QuarantineController` (`/api/admin/quarantine`) | `AuditService`, `HealthService`, `QuarantineService`, `SettingStore` | `SystemMapper(.xml)` | `RetentionJob`, `JdbcRetentionStore` (매일 03시 만료 패킷 배치 삭제) | **DTO(3):** `AuditLogPageResponse`, `HealthResponse`, `RetentionSetting`<br>**VO(2):** `AuditLogVO`, `AuditLogSearchVO` |
| **`device`** (12) | `DeviceController` (`/api/devices`) | `DeviceService` | `DeviceMapper(.xml)` (`device`, `srss_limit`, `device_active_model`) | **`event/`(1):** `DeviceNameChangedEvent` | **DTO(3):** `DeviceUpdateRequest`, `ModelAssignRequest`, `SrssLimitRequest`<br>**VO(4):** `DeviceVO`, `DeviceDetailVO`, `DeviceSearchVO`, `VibActiveModelVO` |
| **`analysis`** (20) | `AnalysisController` (`/api/analysis`), `ImportController` (`/api/import`) | `AnalysisService`, `CsvImportService`, `DspService`, `PacketAccessService`, `VibrationFrameGraph` | `PacketMapper(.xml)` (IDOR 최소 조회, ADXL 세트, 분석 패킷) | — | **DTO(3):** `AnalysisRequest`, `AnalysisSetsResponse`, `MemsCorrectionRequest`<br>**VO(4):** `AdxlSetVO`, `AnalysisPacketVO`, `AnalysisSearchVO`, `PacketRefVO` |
| **`model`** (41) | `ModelController` (`/api/models`) | `ModelService`(초음파 학습·추론·동기화·삭제), `VibModelService`(진동 ProtoNet·HOKO 학습·수동 추론), `ModelQueryService` | `ModelMapper(.xml)` (`ai_model`, `ai_model_packet`, `ai_infer`, 진동 표본 조회) | `AutoInferJob` · `AutoInferStore` · `JdbcAutoInferStore` (초음파), `VibAutoInferJob` · `VibAutoInferStore` · `JdbcVibAutoInferStore` (진동) | **DTO(11):** `AutoInferRequest`, `InferHistoryDeleteRequest`, `InferResponse`, `ModelInferRequest`, `ModelStatusResponse`, `ModelTrainRequest`, `ModelUpdateRequest`, `SampleIdListResponse`, `TrainStartResponse`, `TrainStatusResponse`, `VibSampleHistoryResponse`<br>**VO(16):** `AiInferVO`, `AiModelConfigVO`, `AiModelVO`, `AppliedDeviceVO`, `InferHistorySearchVO`, `InferHistoryVO`, `ModelDetailVO`, `ModelInferStatsVO`, `ModelListItemVO`, `ModelPacketVO`, `PacketInferVO`, `SampleSearchVO`, `TrainingJobVO`, `UltraPacketVO`, `VibSampleInferVO`, `VibSampleVO` |
| **`stats`** (24) | `StatsController` (`/api/stats`), `StatExclusionController` (`/api/stats/exclusions`) | `StatsService`, `StatExclusionService` | `StatsMapper(.xml)`, `StatExclusionMapper(.xml)` (`stat_exclusion`, `stat_recompute`) | `StatsJob` · `StatsStore` · `JdbcStatsStore` (증분·부분·전체 재집계)<br>**support(2):** `StatProfileSummary`, `UltraStatMath` | **DTO(7):** `StatBaselineRequest`, `StatExclusionRequest`, `StatProfileRequest`, `StatsRebuildRequest`, `StatsStatusResponse`, `UltrasonicStatsResponse`, `VibrationStatsResponse`<br>**VO(4):** `SrssLimitVO`, `StatDeviceVO`, `StatExclusionVO`, `StatProfileVO` |
| **`site`** (22) | `SiteController` (`/api/site`) | `SiteService` | `SiteMapper(.xml)` (평면도·배치·현장 상태·이력·하트비트) | `SiteWatchJob` · `SiteWatchStore` · `JdbcSiteWatchStore` · `SiteStateEvaluator` · `AlertNotifier` (이중 알람 감시·Webhook)<br>**`event/`(1):** `SiteRecheckRequested` | **DTO(6):** `EventAckRequest`, `PlacementsRequest`, `PlanCreateResponse`, `PlanListResponse`, `PlanPatchRequest`, `SiteStatusResponse`<br>**VO(6):** `FloorPlanVO`, `SensorPlacementVO`, `SiteEventSearchVO`, `SiteEventVO`, `SiteSensorStatusVO`, `WorkerHeartbeatVO` |
| **`monitor`** (10) | `MonitorController` (`/api/monitor`) | `MonitorService` | — | **`live/`(5):** `LiveEventController`, `MonitorWebSocketConfig`, `MonitorHandshakeInterceptor`, `MonitorWebSocketHandler`, `MonitorHub` | **DTO(2):** `FftCheckRequest`, `MonitorViewSetting` |

---

## 5. 설정 · 마이그레이션 · 테스트 파일

| 파일 경로 (`backend-spring/`) | 역할 요약 |
| :--- | :--- |
| `pom.xml` · `Dockerfile` | Maven 빌드·의존성(Spring Boot 3, Security, Session JDBC, MyBatis, Flyway, WebSocket, Lombok) 및 3-Stage 멀티 스테이지 이미지 빌드 |
| `src/main/resources/application.properties` | 포트, MariaDB KST DataSource, Flyway, Spring Session JDBC, MyBatis `classpath:mapper/**/*.xml`, `app.*` 및 `app.jobs.*` 설정 |
| `src/main/resources/db/migration/V1__init.sql` | Flyway 스키마 전체(31개 테이블)와 초기 데이터. 2026-12-22에 예전 `V1`~`V9`를 합친 파일이며, 이후 스키마 변경은 새 `V2__...sql`부터 추가 |
| `src/test/java/com/sensorplatform/` (14개) | `SessionConfigTest`, `DspSettingsTest`(공식 보정값 출처), `DspGoldenTest`(408건)·`ResultDiff`, `VibFeaturesTest`(8건), `AutoInferJobTest`, `VibAutoInferJobTest`, `MonitorHubTest`, `SiteStateEvaluatorTest`, `SiteWatchJobTest`, `StatsJobTest`, `StatsMathTest`, `RetentionJobTest`, `AdminScopeRulesTest`(관리 범위·역할 상승 방지·센서 그룹 트리 규칙) (총 488건) |
