# `frontend-react` 세부 가이드

> **범위**: `frontend-react/` 폴더의 파일별 역할과 주요 클래스·함수·컴포넌트 (React 18 + Vite 6 + TypeScript SPA, 현재 코드 기준)  
> **다른 서비스**: [backend-spring-세부-가이드.md](./backend-spring-세부-가이드.md) · [sensor-ai-세부-가이드.md](./sensor-ai-세부-가이드.md) · [sensor-ingestor-세부-가이드.md](./sensor-ingestor-세부-가이드.md)  
> **관련 문서**: 전체 구성은 [README.md](../README.md), 구현 방식은 [개발자-구현-가이드.md](./개발자-구현-가이드.md), 배포 파일(`deploy/`)은 [운영-배포-가이드.md](./운영-배포-가이드.md) 1장

| 항목 | 내용 |
| :--- | :--- |
| 역할 | 현장 현황·실시간 모니터(WS)·데이터 분석·통계(제외 규칙 포함)·초음파/진동 AI 모델(ProtoNet·HOKO)·장치/도면/권한 관리 SPA |
| 기술 스택 | React 18, TypeScript 5.6, Vite 6, Chart.js, React Router |
| 핵심 소스 수 | TS/TSX 37 + CSS 2 |
| 포트 | 빌드 후 `backend-spring` 단일 오리진 서빙 (개발 `5173`) |

---

## 1. 진입점 · API · 인증 · 공통 라이브러리 (10개)

| 파일 경로 (`frontend-react/src/`) | 역할 요약 |
| :--- | :--- |
| `main.tsx` · `vite-env.d.ts` | React 진입점, 전역 Provider 계층, `React.lazy` 7개 페이지 코드 분할, `RequireAuth`·`HomeRedirect` 라우트 가드 |
| `api/client.ts` | 동일 오리진 HTTP 클라이언트(`api.get/post/put/patch/del`), `XSRF-TOKEN` 자동 발급/첨부, RFC 7807 → `ApiError` 변환, 401 전역 핸들러 |
| `api/types.ts` | 백엔드 REST API 전체 요청·응답 TypeScript 인터페이스(초음파/진동 AI, HOKO, 통계 제외, 이중 알람, WebSocket 포함) |
| `auth/AuthContext.tsx` | 로그인 세션·동적 역할·`allowedPages` 컨텍스트 및 `hasPage`·`firstAllowedPath` 헬퍼 |
| `lib/devices.ts` | 사용자 접근 가능 장치 목록 로드 훅(`useDevices`) 및 센서 종류 판별(`sensorKind`, `isUltra`) |
| `lib/format.ts` | 날짜·상대 경과 시간·숫자·부호·장치 라벨 포맷 및 상태(`ai_warn` 포함)/역할/센서 한글 라벨 상수 |
| `lib/graph.ts` | Chart.js 인터랙티브 그래프 엔진(양축/단축 휠 줌, 패닝, 고정 커서 Pin, 키보드 이동, 우클릭 메뉴, 다중 축 잠금, 테마 재도색) |
| `lib/theme.tsx` | White / Gray / Dark 3종 테마 상태 관리, 다중 탭 동기화, 차트 즉시 재도색(`repaintCharts`) |
| `lib/useMonitorSocket.ts` | `/ws/monitor` WebSocket 연결·구독(`subscribe`)·지수 백오프 재연결 훅(단절 시 REST 폴링 폴백 연계) |

## 2. 공용 UI · 도메인 컴포넌트 (`components/`)

| 파일 경로 (`frontend-react/src/components/`) | 역할 요약 |
| :--- | :--- |
| `Layout.tsx` | 인증 후 상단 내비게이션(권한별 동적 메뉴) 및 테마 전환 스위처 |
| `ui.tsx` | `ToastProvider`, `Modal`, `StateBadge`, `Pager`, `Empty`, `ErrorBox`, `Tabs`, `useLoad`(AbortController), `usePolling`(탭 가시성), `useAction` |
| `Graph.tsx` · `MiniChart.tsx` | `GraphCard`·다중 축 잠금 `AxisBar` 및 통계 대시보드용 경량 스파크라인 `MiniChart` |
| `SensorIcons.tsx` | 초음파/PIEZO/MEMS(ADXL) 인라인 SVG 아이콘 및 배터리 게이지 배지 |
| `VibOptions.tsx` | 진동 분석 옵션 폼(단위·창함수·HPF/LPF/Notch·FFT 평균·PSD·MEMS 보정) 및 결과 요약 컴포넌트 |
| `UltraDbEditor.tsx` | 초음파 dB SPL 오프셋·주파수 보정표 조회/편집기(저장 시 초음파 통계 자동 재집계). 입력 칸은 분석 서랍의 임시 보정과 공용 |
| `ModelGlobalSettings.tsx` | 진단모델 모델 관리 탭의 전체 설정 카드(초음파 기본 모델 임계치·전체 자동 추론, 진동 자동 추론·정지 기준) |
| `DataManagement.tsx` | 관리자 › 데이터 관리 탭(원본 보관 기간, 누적 CSV 가져오기, 격리 파일 현황) |
| `FloatingWindow.tsx` | 화면 위에 떠 있는 창(이동·크기 조절·접기, 위치·크기를 브라우저에 기억). 수신 모니터 로그 창에 사용 |
| `ModelLayout.tsx` | 진단모델 초음파·진동 공용 배치 도구(목록 폭, 그래프별 표시, 세로 확대). 브라우저에 기억 |
| `SensorModelTable.tsx` | 진단모델 모델 관리 탭의 **센서(MAC)별 적용 모델** 표와, 데이터 확인 탭의 자동 판정 안내(판정하지 않는 이유) |
| `TrainAlgorithm.tsx` | 초음파·진동 학습 모달 공용 **알고리즘 선택(`ProtoNet | HOKO`)** 및 알고리즘별 하이퍼파라미터 입력 컴포넌트 |
| `StatExclusion.tsx` | **통계 제외 규칙(`stat_exclusion`)** 구간/패킷/세트 등록·목록·해제 및 부분 재집계 연계 컴포넌트 |
| `PlanEditor.tsx` | 평면도 CRUD(관리 그룹 지정, 편집 가능한 평면도만 수정·삭제) 및 드래그 앤 드롭 센서 배치 편집기 |
| `RoleManager.tsx` | 동적 역할(`app_role`) CRUD 및 메뉴·하위 탭·관리자 탭 권한 매트릭스 편집기(비관리자는 내 권한 안의 키만 부여, 기본·자기·더 큰 역할은 보기 전용) |
| `ScopeGroupSelect.tsx` | 내 관리 범위의 센서 그룹 선택 상자(경로 이름 표시). 센서 등록·평면도 관리 그룹 지정에 사용 |

## 3. 페이지 화면 컴포넌트 (`pages/`, 11개)

| 파일 경로 (`frontend-react/src/pages/`) | 역할 요약 |
| :--- | :--- |
| `LoginPage.tsx` | 로그인 화면(오픈 리다이렉트 방지 복귀, 테마 전환) |
| `AccountPage.tsx` | 내 계정(`/account`): 아이디·역할·소속 그룹, 본인 비밀번호 변경. 로그인 사용자 누구나(권한 키 없음), 사용자 칩 이름으로 진입 |
| `SitePage.tsx` | 현장 센서 현황 대시보드(평면도 줌·마커, 진동 ISO + AI 이중 알람 `ai_warn` 표시, 이벤트 ack, 워커 중단 경고 배너) |
| `MonitorPage.tsx` | 실시간 MQTT 수신 모니터(`LIVE` WebSocket / `POLL` 자동 전환, MAC 칩 그리드, MQTT 원격 명령·미리보기, 실시간 진동/초음파 그래프, 떠 있는 수신 로그 창, IFFT 검증) |
| `AnalysisPage.tsx` | 과거 데이터 분석 스튜디오(서랍 레이아웃, 진동 RAW·FFT/PSD, 초음파 겹쳐 그리기, 속도 RMS 이력 모달, CSV·ZIP 내보내기) |
| `StatsPage.tsx` | 진동(ISO SRSS)·초음파(dB·ΔdB) 통합 통계 대시보드, 기준 기간/프로파일 관리, 통계 제외(`StatExclusion`) 연동, 전체 재집계 |
| `ModelsPage.tsx` | AI 진단모델 통합 화면(초음파/진동 도메인 전환, 데이터 확인·추론 테스트·모델 관리 탭, ProtoNet/HOKO 학습·상세·임계치) |
| `VibModelsPanel.tsx` | 진동 AI(PIEZO 패킷 · ADXL 3축 세트) 화면. 초음파와 같은 3개 탭: 데이터 확인(표본 목록·RAW/FFT 그래프·추론 이력·학습) · 추론 테스트(RAW/FFT 그래프·수동 추론 최대 50건·축별 배율·테스트 이력) · 모델 관리(적용·상세·임계치). 탭·센서·종류는 URL(`tab`·`mac`·`type`)이 기준 |
| `DevicesPage.tsx` | 장치 목록·일괄 편집·사전 등록·상세 모달(위치/사진/표시/SRSS 구간/초음파·진동 적용 모델) |
| `SettingsPage.tsx` | 통합 설정 허브(권한별 동적 탭: 장치·진동 통계 기준·초음파 dB·MEMS 보정). 예전 탭 주소는 새 위치로 이동 |
| `AdminPage.tsx` | 사용자·계층형 센서 그룹·역할·감사 로그·데이터 관리·평면도 배치 화면. 탭마다 권한 키(`admin.*`)로 노출, 비관리자는 소속 그룹 범위만. 하위 그룹 센서 배정 후보는 상위 그룹 센서 |

## 4. 스타일 · 설정 파일
- `src/styles/app.css`(테마 토큰·디자인 시스템), `src/styles/legacy.css`(분석 서랍·모니터 칩·도면 마커·통계 카드 전용 스타일), `package.json`, `package-lock.json`, `vite.config.ts`, `tsconfig.json`, `index.html`, `public/favicon.svg`.
