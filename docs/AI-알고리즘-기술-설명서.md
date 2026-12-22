# AI 이상 탐지 알고리즘 기술 설명서 (1D CNN ProtoNet · HOKO)

본 문서는 적용된 2종의 비지도(One-Class) 이상 탐지 알고리즘인 **1D CNN One-Class ProtoNet**과 **HOKO(DV-HOKO)**에 대해 **모델 구조, 학습 과정, 추론·임계치 판정 원리, 하이퍼파라미터의 의미와 튜닝 기준**을 정리하고, 이 알고리즘들이 **플랫폼 안에서 어떻게 학습·적용·판정·알람으로 이어지는지**를 설명한다.

| 읽는 사람 | 먼저 읽을 곳 |
| :--- | :--- |
| 기획·PM·현장 담당자 (AI 비전공) | [0장](#0-한눈에-보기-비전공자용) → [6장](#6-플랫폼-안에서의-동작) → [8장](#8-검증-결과와-한계) |
| 개발자 (화면·서버 연동) | [6장](#6-플랫폼-안에서의-동작) → [7장](#7-기본-모델) → 필요할 때 1~5장 |
| AI 담당자 (모델 개선·튜닝) | 1~5장 → [8장](#8-검증-결과와-한계) → [9장](#9-알고리즘-출처와-참고문헌) |

---

## 0. 한눈에 보기 (비전공자용)

### 0.1 이 AI가 하는 일
- 설비가 **정상일 때의 데이터만** 모아 학습하고, 새로 들어온 데이터가 그 정상 패턴에서 **얼마나 벗어났는지**를 점수로 계산한다.
- 고장 데이터를 미리 모을 필요가 없다. 반대로 말하면, **"무슨 고장인지"는 알려 주지 않고 "평소와 다르다"만 알려 준다.**
- 남은 수명 예측, 고장 원인 분류는 하지 않는다.

### 0.2 점수 읽는 법

| 모델 | 화면 점수의 뜻 | 이상 판정 |
| :--- | :--- | :--- |
| 진동 모델 전체, 초음파 HOKO | 정상 기준선 대비 **배율**. `1.0`이 기준선 | 점수 `≥ 1.0` |
| 초음파 ProtoNet | 정상 중심에서 떨어진 **거리**. 모델마다 임계치가 다름 | 점수 `≥ 모델 임계치` |

예) 진동 모델 점수 `0.4` = 정상 범위 안, `1.0` = 정상의 가장 바깥 경계, `3.0` = 경계의 3배만큼 벗어남.
진동 ADXL은 X·Y·Z 축별 배율이 따로 계산되므로, 결과 상세에서 **어느 축이 가장 크게 벗어났는지** 볼 수 있다.

### 0.3 두 알고리즘 중 무엇을 고르나
- **ProtoNet (기본값)**: 빠르고 가볍다. "특정 주파수가 커졌다" 같은 스펙트럼 모양 변화에 강하다. 초음파와, 필터로 관심 대역을 정해 둔 진동에 맞다.
- **HOKO**: 학습이 더 오래 걸리지만 충격·포락선 변조처럼 **시간에 따라 흔들리는 패턴**에 강하다. 베어링·기어 같은 회전체 진동에 맞다.
- 자세한 비교는 [5장](#5-두-알고리즘-비교-및-선택-기준).

### 0.4 운영에서 꼭 지킬 것
1. 학습 데이터는 **정상 운전 구간만**, 가능하면 **50건 이상**, 부하·온도·회전수가 바뀌는 구간을 고르게 포함한다.
2. 설비가 멈춘 구간은 자동으로 빠지지만(진동), 점검·이상 구간은 사람이 빼야 한다(통계 제외 기능과 연동, [6.2절](#62-학습-흐름)).
3. **센서를 옮기거나 설비 운전 조건이 크게 바뀌면 다시 학습**한다([8.3절](#83-재학습이-필요한-경우)).

---

## 1. 공통 전제: 정상 데이터 기반 One-Class 이상 탐지

두 알고리즘 모두 고장(이상) 라벨 없이 **정상 운전 데이터만(최소 5건 ~ 최대 500건)**으로 학습한다.

- **학습/검증 분할:** 전체 정상 데이터 $N$건을 고정 시드(`42`)로 학습 집합과 검증 집합으로 나눈다. 검증 건수는 약 20%(최소 4건, 최대 50건; 단 소량 표본 시 최소 학습 2건·검증 1건 보장)이다.
  $$N_{\text{val}} = \max\!\left(1,\; \min\!\left(50,\; \max(4, \mathrm{round}(0.2N)),\; \lfloor N/2 \rfloor,\; N - 2\right)\right)$$
  다채널 진동(ADXL X·Y·Z)은 모든 채널에 동일한 분할 인덱스를 적용해 같은 시점의 측정 세트가 학습과 검증에 나뉘지 않게 한다.
- **보수적 임계치 산출식 (`calc_threshold`):** 두 알고리즘 모두 검증 정상 데이터의 점수 분포 $\mathbf{s}$로부터 아래 3가지 기준 중 최댓값을 임계치 $\tau$로 결정한다.
  $$\tau = \max\!\Big(P_{99.9}(\mathbf{s}) \times 1.3,\;\; \max(\mathbf{s}) \times 1.3,\;\; \mu(\mathbf{s}) + 6\,\sigma(\mathbf{s})\Big)$$
- **다채널(축별) 종합 판정 규칙:** 진동 3축(`X, Y, Z`)이나 채널 묶음 모델은 채널마다 독립된 모델과 채널 임계치 $\tau_c$를 학습한다. 추론 시 각 채널의 점수를 해당 채널 임계치로 나눈 **배율(ratio)** 중 최댓값을 최종 점수로 사용한다.
  $$r_c = \frac{s_c}{\tau_c}, \qquad S = \max_{c \in \mathcal{C}} r_c, \qquad \text{이상 판정: } S \ge 1.0$$
  따라서 어떤 한 축이라도 정상 기준($1.0$)을 넘으면 이상으로 판정되며, 어느 축의 배율이 가장 큰지로 원인 축을 파악할 수 있다.

---

## 2. 알고리즘 1: 1D CNN One-Class ProtoNet

### 2.1 핵심 원리
정상 신호들을 1D CNN 인코더 $f_\theta$에 통과시켰을 때, **정상 데이터는 하나의 중심점(Prototype, $\mathbf{c}$) 근처에 가깝게 모이고, 정상과 다른 변형 패턴(가상 이상)은 중심에서 멀어지도록** 임베딩 공간을 학습하는 메트릭 러닝 방식이다.

### 2.2 입력 데이터
- **초음파 (`ultra_cnn_protonet`):** 320개 주파수 빈의 FFT 크기 스펙트럼 $M \in \mathbb{R}^{320}$을 그대로 입력한다.
- **진동 (`vib_protonet`):** 원시 파형을 DC 제거 → 필터(HPF/LPF/Notch) → 창함수 → 50% 겹침 Welch PSD로 변환하고 물리 단위($\mathrm{g}^2/\mathrm{Hz}$)로 환산한 뒤, $0 \sim f_{\max}$ 구간을 16의 배수 칸(`64 ~ 512`칸)의 균등 주파수 격자로 평균화하고 상용로그를 취해 입력한다.
  $$x_b = \log_{10}\!\left(\max(\mathrm{PSD}_b,\; 10^{-12})\right)$$
  PIEZO는 1채널, ADXL은 X·Y·Z 3채널 각각을 별도 입력으로 사용한다.

### 2.3 신경망 구조

```mermaid
flowchart LR
    IN["입력 [B, 1, L]<br/>초음파 L=320 / 진동 L=64..512"]
    SA["SpatialAttention1D (k=7)<br/>※ 진동 전용"]
    B1["Block 1<br/>Conv1d(1→F, k=4, s=2, p=1)<br/>GELU"]
    B2["Block 2<br/>Conv1d(F→2F, k=4, s=2, p=1)<br/>InstanceNorm1d + GELU"]
    B3["Block 3<br/>Conv1d(2F→4F, k=4, s=2, p=1)<br/>InstanceNorm1d + GELU"]
    B4["Block 4<br/>Conv1d(4F→8F, k=4, s=2, p=1)<br/>InstanceNorm1d + GELU"]
    B5["Block 5<br/>Conv1d(8F→16F, k=4, s=1, p=1)<br/>InstanceNorm1d + GELU"]
    GAP["AdaptiveAvgPool1d(1)<br/>→ 임베딩 벡터 [B, 16F]"]

    IN --> SA --> B1 --> B2 --> B3 --> B4 --> B5 --> GAP
```

| 계층 | 연산 | 출력 형상 ($F=\text{filters}$, 기본 $20$) | 역할 |
| :--- | :--- | :--- | :--- |
| **SpatialAttention1D** *(진동 전용)* | 채널 평균·최댓값 결합 → `Conv1d(2→1, k=7, pad=3)` → `Sigmoid` → 원소별 곱 | `[B, 1, L]` | 결함 특징이 나타나는 주파수 위치에 높은 가중치를 부여하고 배경 잡음 대역 억제 |
| **Downsample 1** | `Conv1d(1→F, k=4, s=2, p=1)` + `GELU` *(InstanceNorm 없음)* | `[B, F, L/2]` | 입력 스펙트럼의 절대 크기(레벨) 정보를 보존하며 국소 패턴 추출 |
| **Downsample 2** | `Conv1d(F→2F, k=4, s=2, p=1)` + `InstanceNorm1d` + `GELU` | `[B, 2F, L/4]` | 특징 채널 확장 및 해상도 1/4 축소 |
| **Downsample 3** | `Conv1d(2F→4F, k=4, s=2, p=1)` + `InstanceNorm1d` + `GELU` | `[B, 4F, L/8]` | 중규모 스펙트럼 형상 패턴 학습 |
| **Downsample 4** | `Conv1d(4F→8F, k=4, s=2, p=1)` + `InstanceNorm1d` + `GELU` | `[B, 8F, L/16]` | 광역 대역 특징 통합 |
| **Downsample 5** | `Conv1d(8F→16F, k=4, s=1, p=1)` + `InstanceNorm1d` + `GELU` | `[B, 16F, L/16-1]` | 고수준 표현 정제 (길이 유지) |
| **AdaptiveAvgPool1d(1)** | 시퀀스 축 전역 평균 풀링 | `[B, 16F]` (기본 `320`차원) | 입력 길이 $L$과 무관한 고정 길이 임베딩 벡터 생성 |

- 가중치 초기화: 모든 `Conv`/`Linear` 가중치는 $\mathcal{N}(0, 0.02^2)$, 편향은 `0`으로 초기화한다.

### 2.4 모델 학습 과정 (어떻게 모델을 만드는가)

```mermaid
flowchart TD
    S0["1. 정상 데이터 분할<br/>Train / Val (약 80:20, seed=42)"]
    S1["2. 에피소드 배치 구성 (에포크당 20회)<br/>Support: 정상 n_support건<br/>Query(+): 정상 n_query건<br/>Query(-): 정상 복제본에 RandAugment 적용 n_query건"]
    S2["3. CNN 인코딩 & Support 중심 계산<br/>c = mean(f(Support))"]
    S3["4. 대조 손실 계산 & 역전파 (AdamW)<br/>L = Σ d(Query+, c) + Σ 1 / d(Query-, c)"]
    S4["5. 최종 프로토타입 산출 (eval 모드)<br/>c_final = mean(f(전체 Train 정상))"]
    S5["6. 검증 점수 & 임계치 결정<br/>val_scores = ||f(Val) - c_final||_2<br/>threshold = calc_threshold(val_scores)"]

    S0 --> S1 --> S2 --> S3
    S3 -- "epochs 반복" --> S1
    S3 --> S4 --> S5
```

1. **가상 이상(Pseudo-Anomaly) 합성 — `RandAugment(n=7, m=6)`:**
   정상 데이터만으로 대조 학습을 수행하기 위해, 음성 쿼리(`Query(-)`)를 꺼낼 때마다 아래 7종 1D 변형 중 무작위 `n=7`개를 선택해 강도 `m=6`(최대 강도의 60%)으로 순차 적용한다.

   | 변형 연산 | 최대 강도 | 신호에 가하는 왜곡 |
   | :--- | :---: | :--- |
   | `flip` | `1.0` | 주파수 축 좌우 반전 |
   | `jitter` | `0.24` | 가우시안 랜덤 노이즈 가산 |
   | `scailing` | `0.8` | 전체 진폭에 무작위 배율 $\mathcal{N}(1, \sigma)$ 곱셈 |
   | `magnitude_warp` | `1.6` | 4개 매듭점 3차 스플라인 곡선으로 진폭 포락선 왜곡 |
   | `time_warp` | `1.6` | 3차 스플라인으로 주파수 축을 비선형 신축 후 재보간 |
   | `window_slice` | `0.8` | 일부 구간을 절단한 뒤 원래 길이로 확대 보간 |
   | `window_warp` | `0.8` | 임의 구간만 0.5배 압축 또는 2.0배 신장 후 재보간 |

2. **에피소드 배치 구성 (`KAERIBatchSampler`):**
   - 매 에포크마다 `n_iters = 20`개의 에피소드를 비복원 추출로 생성한다.
   - 1개 에피소드의 총 샘플 수는 `n_support + 2 × n_query`이다. 학습 정상 데이터 수가 `n_support + n_query`보다 적으면 데이터를 반복(tiling)하여 에피소드 크기를 맞춘다.
3. **손실 함수 및 최적화:**
   - Support 집합의 평균 벡터를 해당 에피소드의 프로토타입 $\mathbf{c}$로 삼고, Query 임베딩과의 L2 유클리드 거리(수치 안정용 $+10^{-12}$, 최솟값 `1e-6` 클램프)를 구한다.
   $$\mathcal{L} = \sum_{j \in Q_{\text{normal}}} d\!\left(f_\theta(\mathbf{x}_j), \mathbf{c}\right) \;+\; \sum_{k \in Q_{\text{aug}}} \frac{1}{d\!\left(f_\theta(\tilde{\mathbf{x}}_k), \mathbf{c}\right)}$$
   - 정상 Query는 중심 $\mathbf{c}$에 붙이고($d \downarrow$), 가상 이상 Query는 중심에서 밀어낸다($1/d \downarrow$).
   - 옵티마이저는 `AdamW`, 학습률 스케줄러는 `CosineAnnealingWarmRestarts(T_0=25)`를 사용한다.
4. **프로토타입 및 임계치 확정:**
   - 학습 완료 후 평가 모드(`eval`)에서 전체 학습 정상 데이터의 평균 임베딩 $\mathbf{c}_{\text{final}}$을 저장한다.
   - 검증 정상 데이터와 $\mathbf{c}_{\text{final}}$ 간의 거리로 `calc_threshold`를 계산한다. 진동(`vib_protonet`)은 미세 잡음에 의한 오탐을 막기 위해 채널 임계치에 최소 하한 **`0.05`**를 적용한다($\tau_c = \max(\tau_c^{\text{raw}}, 0.05)$).

### 2.5 추론 과정 (어떻게 이상을 판정하는가)
1. 새 입력 스펙트럼 $\mathbf{x}$를 학습된 CNN 인코더 $f_\theta$에 통과시켜 $16F$차원 임베딩 $\mathbf{z} = f_\theta(\mathbf{x})$를 얻는다.
2. 저장된 정상 프로토타입 $\mathbf{c}_{\text{final}}$과의 L2 유클리드 거리를 계산한다.
   $$d(\mathbf{x}) = \|\mathbf{z} - \mathbf{c}_{\text{final}}\|_2$$
3. **판정:**
   - **초음파:** $d(\mathbf{x}) \ge \tau$ 이면 **이상**, 미만이면 **정상**.
   - **진동:** 각 채널(PIEZO 또는 X·Y·Z)마다 $r_c = d_c(\mathbf{x}_c) / \tau_c$를 계산하고, $S = \max_c r_c \ge 1.0$ 이면 **이상**, 미만이면 **정상**.

### 2.6 ProtoNet 주요 하이퍼파라미터 요약
> 각 파라미터의 상세 동작 원리·증감 효과·표본 규모별 권장 조합은 [4.1절](#41-1d-cnn-protonet-하이퍼파라미터)을 참고한다.

| 파라미터 | 기본값 | 허용 범위 | 한 줄 요약 |
| :--- | :---: | :---: | :--- |
| `epochs` | `20` | `1 ~ 1000` | 에피소드 학습 반복 횟수 (`1 epoch = 20 에피소드`) |
| `lr` | `0.00005` (`5e-5`) | `(0, 1)` | `AdamW` 초기 학습률 (`T_0=25` 코사인 워밍 리스타트) |
| `filters` | `20` | `1 ~ 256` | 1단 Conv 채널 수 (최종 임베딩 차원 = `16 × filters`) |
| `support` | `5` | `1 ~ 100` | 에피소드마다 정상 중심(Prototype) 계산에 쓰는 정상 표본 수 |
| `query` | `8` | `1 ~ 100` | 에피소드마다 손실 계산에 쓰는 정상·가상 이상 쿼리 수(각각 `query`개) |

---

## 3. 알고리즘 2: HOKO (DV-HOKO, Dual-View Koopman-Mori Field)

### 3.1 핵심 원리
HOKO(DV-HOKO)는 **가상 이상 증강을 쓰지 않고**, 정상 신호의 시간(또는 좌표) 흐름 자체를 물리 동역학 관점에서 학습하는 자기지도(Self-Supervised) 이상 탐지 알고리즘이다.

- **Koopman 연산자(선형 위상 진화):** 정상 주기 신호가 다음 구간으로 넘어갈 때 예측되는 규칙적인 회전(위상 진행) 성분.
- **Mori-Zwanzig 혁신(Innovation) 및 기억항:** 단순 선형 회전 예측에서 벗어나는 충격·마찰·비선형 잔차 성분.

정상 데이터만으로 **"현재까지의 동역학 맥락으로 다음 1~2구간을 예측"**하도록 학습한 뒤, 인코더가 요약한 **56차원 동역학 상태 벡터**의 정상 분포(평균·표준편차)로부터 얼마나 벗어났는지(RMS z-거리)로 이상을 판정한다.

### 3.2 입력 데이터
HOKO는 내부에서 신호를 32개 주파수 대역으로 직접 분해해 포락선을 추출하므로 **사전 필터링이나 PSD 변환을 하지 않는다.**

- **진동 (`vib_hoko`):** DC 성분만 제거하고 물리 단위($\mathrm{g}$)로 환산한 **원시 파형**을 입력한다(HPF/LPF 미적용 — LPF 적용 시 고주파 대역 다수가 0이 되어 대역 분해 의미가 약화됨).
  - 제약 조건: 학습 표본 전체의 샘플링 속도($F_s$)가 동일해야 하며, 파형 길이는 최소 **`512`샘플** 이상이어야 한다. 추론 시에도 동일한 $F_s$와 학습 길이 이상의 샘플이 필요하다(더 길면 앞쪽 학습 길이만큼 사용).
- **초음파 (`ultra_hoko`):** 패킷 1건의 320빈 스펙트럼 $M$을 1차원 신호로 취급하되, 최소 입력 길이(`512`)보다 짧으므로 `[0, 1]` 구간을 **512점으로 선형 보간**하여 스펙트럼 형상 구조를 학습한다.

### 3.3 모델 구조 및 신호 변환 파이프라인

```mermaid
flowchart TD
    IN["입력 신호 [B, L] (L ≥ 512)"]
    ENV["1. 32대역 해석적 포락선 (Analytic Envelope)<br/>DC 제거 → rfft → 32 균등 대역 Hilbert 마스크 → ifft → |·|<br/>→ 256좌표 평균 풀링: [B, 32, 256]"]
    SC["2. 고정 스케일 정규화<br/>envelope / scale (진폭 변화 정보 보존)"]
    MIX["3. BalancedSubbandAttentionMixer<br/>푸리에 좌표 기저(11D) × 쿼리(4×11)<br/>Sinkhorn-Knopp 20회 → log1p: [B, 4, 256]"]
    STAT["정적 상태 state_obs [B, 8]<br/>대역별 평균 level(4) + 퍼짐 spread(4)"]
    DFT["4. 중심화 + 슬라이딩 선택 DFT<br/>WINDOW=32, HOP=8 (29개 창), Hann 창<br/>15개 차수 모드 (0.5 ~ 7.5)<br/>복소 궤적 paths [B, 29, 4, 15, 2]"]
    VIEW["5. Koopman-Mori 3-View 분해<br/>① 관측 뷰 (인과적 누적 에너지 정규화)<br/>② 위상 동기화 뷰 (역회전 고정)<br/>③ 모리 혁신 뷰 (실제값 - 1-step Koopman 예측값)"]
    TR["6. Causal Transformer Encoder<br/>임베딩 48D · 4-Head · 1-Layer · FFN 96<br/>상삼각 Causal Mask + 차수 임베딩"]
    TRAIN["[학습 헤드] Field Decoder(12D)<br/>+ Multi-Horizon Forecast (h=1, 2)<br/>예측 오차 MSE 최소화"]
    STATE["[상태 추출] state_base [B, 56]<br/>마지막 창 15차수 평균(48D) ∥ state_obs(8D)"]
    Z["[추론 점수] RMS z-거리<br/>|| (state_base - base_mean) / base_std ||_2 / √56"]

    IN --> ENV --> SC --> MIX
    MIX --> STAT
    MIX --> DFT --> VIEW --> TR
    TR --> TRAIN
    TR --> STATE
    STAT --> STATE
    STATE --> Z
```

#### 각 단계의 수학적 처리
1. **32대역 해석적 포락선 (`envelopes`):**
   - 입력 파형에서 평균(DC)을 제거한 뒤 `rfft`로 주파수 스펙트럼을 구하고, 전체 주파수 빈을 32개 균등 대역(`ATOMS=32`)으로 나눈다.
   - 각 대역의 양(+)의 주파수 성분에 2배 가중(Hilbert 단측 마스크)을 곱하고 `ifft` 후 절댓값 $|\cdot|$을 취해 대역별 포락선을 계산한 뒤, 좌표 축을 `256`칸(`COORDS=256`)으로 평균 축소한다 $\rightarrow [B, 32, 256]$.
2. **고정 스케일 정규화 (`scale`):**
   - 학습 데이터의 포락선 RMS 중앙값 $\text{scale} = \max(\operatorname{median}_i \mathrm{RMS}(E_i), 10^{-6})$을 구해 모델에 고정한다.
   - **샘플별 개별 표준화를 하지 않으므로**, 설비 이상으로 전체 진폭 에너지가 증가했을 때 그 변화가 지워지지 않고 점수로 반영된다.
3. **Sinkhorn 균형 주파수 혼합기 (`BalancedSubbandAttentionMixer`):**
   - 32개 대역 위치 $u \in [0, 1]$에 대해 11차원 좌표 기저 $[1, u, u^2, \sin(k\pi u), \cos(k\pi u)]_{k=1..4}$를 만들고, 학습 가능한 쿼리 $Q \in \mathbb{R}^{4 \times 11}$와의 내적에 **Sinkhorn-Knopp 반복(20회)**을 적용해 32개 대역을 4개 캐리어 대역(`CARRIER_BANDS=4`)으로 균등 분배(대역당 평균 8개 분량)한다. 특정 대역으로만 쏠리는 Mode Collapse를 방지한다.
   - 압축된 4대역 포락선에 $\log(1 + \cdot)$를 취해 `local` $\in \mathbb{R}^{B \times 4 \times 256}$을 얻는다.
4. **정적 상태 및 슬라이딩 선택 DFT:**
   - **정적 상태(8차원):** 4개 캐리어 대역별 좌표 평균 `level`(4D)과 중심화 표준편차 `spread`(4D).
   - **선택 DFT:** `local - level`을 창 길이 `32`, 이동 간격 `8`로 자른 `29`개 창에 Hann 창을 곱하고, `15`개 차수 모드 $k \in \{0.5, 1.0, 1.5, \dots, 7.5\}$(창 이동량 $\Delta r = 8/16 = 0.5$)에 대한 복소 계수(실수·허수)를 추출한다 $\rightarrow [B, 29, 4, 15, 2]$.
5. **Koopman-Mori 3-View 분해 (`_causal_states`):**
   - **관측 뷰 (`normalized`):** 시점 $t$까지의 인과적 누적 에너지로 스케일을 정규화한 복소 상태 $\mathbf{z}_{t,k}$.
   - **동기화 뷰 (`locked`):** 회전각 $-2\pi t k \Delta r$ 만큼 역회전시켜 회전 좌표계에 고정한 상태.
   - **모리 혁신 뷰 (`innovation`):** 직전 시점 상태를 $+2\pi k \Delta r$ 만큼 선형 회전시킨 Koopman 예측치와 실제 관측의 오차:
     $$\mathbf{e}_{t,k} = \mathbf{z}_{t,k} - R(+2\pi k \Delta r)\mathbf{z}_{t-1,k}$$
     규칙적인 주기 성분은 상쇄되고 충격·결함·불규칙 변동만 남는다.
   - 세 뷰를 합친 `24`차원($6 \times 4$대역) 특징을 `48`차원으로 투영하고 시간 위치 임베딩을 더한 뒤, 미래 시점을 가리는 **상삼각 Causal Mask** 기반 `TransformerEncoder`(4-head, 1-layer, FFN 96)로 인코딩하고 차수 임베딩을 결합한다.

### 3.4 모델 학습 과정 (어떻게 모델을 만드는가)

```mermaid
flowchart TD
    H0["1. 정상 데이터 분할<br/>Train / Val (약 80:20, seed=42)<br/>+ 32대역 포락선 사전 계산"]
    H1["2. 고정 스케일 산출<br/>scale = median(RMS(Train 포락선))"]
    H2["3. 자기지도 다음 구간 예측 학습 (AdamW)<br/>오프셋 h=1, 2에 대해<br/>MSE(Koopman 회전 예측 + 기억 보정항 - 실제 다음 상태) 최소화"]
    H3["4. 정상 동역학 분포 등록 (eval 모드)<br/>전체 Train의 56차원 state_base 추출<br/>base_mean(56), base_std(56) 저장"]
    H4["5. 검증 점수 & 채널 임계치 결정<br/>val_scores = RMS z-거리(Val)<br/>channel_threshold = calc_threshold(val_scores)"]

    H0 --> H1 --> H2
    H2 -- "epochs 반복" --> H2
    H2 --> H3 --> H4
```

1. **포락선 사전 계산 및 스케일 고정:** 학습·검증 신호의 `[32, 256]` 포락선을 한 번에 계산하고, 학습 집합의 RMS 중앙값을 `model.scale`에 고정한다.
2. **자기지도 다중 구간 예측 학습 (`forecast_loss`):**
   - 디코더(`field_decoder` 48→96→12D → `memory_forecast_head`)가 현재 상태로부터 $h=1, 2$스텝 뒤의 비마르코프 기억 보정항 $\mathbf{m}_{t,h,k}$를 출력한다.
   - 선형 회전 예측과 기억 보정항의 합이 실제 미래 상태 $\mathbf{z}_{t+h,k}$와 일치하도록 MSE를 최소화한다.
   $$\mathcal{L}_{\text{HOKO}} = \frac{1}{2}\sum_{h=1}^{2}\operatorname{MSE}\!\Big(R(+2\pi k \Delta r \cdot h)\mathbf{z}_{t,k} + \mathbf{m}_{t,h,k},\;\; \mathbf{z}_{t+h,k}\Big)$$
   - `AdamW` 옵티마이저로 `epochs`만큼 미니배치(`batchSize`) 학습을 수행한다.
3. **56차원 정상 상태 분포 등록 (`base_mean`, `base_std`):**
   - 학습 완료 후 평가 모드에서 전체 학습 정상 데이터의 마지막 창 15개 차수 평균(`48`차원)과 정적 상태(`level` 4D + `spread` 4D = `8`차원)를 이어 붙인 **56차원 상태 벡터 $\mathbf{h}(\mathbf{x}) \in \mathbb{R}^{56}$**를 추출한다.
   - 각 차원별 평균 $\boldsymbol{\mu}$와 표준편차 $\boldsymbol{\sigma} = \operatorname{std}(\mathbf{h}) + 10^{-6}$를 모델 내부 버퍼에 저장한다.
4. **검증 및 채널 임계치 확정:**
   - 검증 정상 집합의 RMS z-거리 분포에 `calc_threshold`를 적용해 채널별 임계치 $\tau_c$를 확정한다. 다채널(ADXL X·Y·Z)은 각 채널을 독립적으로 1~4단계 학습한다.

### 3.5 추론 과정 (어떻게 이상을 판정하는가)
1. 입력 신호의 길이가 `512` 미만(초음파 320점)이면 `512`점으로 선형 보간하고, 진동은 학습 길이만큼 자른다.
2. 32대역 포락선을 계산한 뒤 학습 때 고정한 `scale`로 나누어 모델을 통과시켜 **56차원 상태 벡터 $\mathbf{h}(\mathbf{x})$**를 추출한다.
3. 저장된 정상 분포 $(\boldsymbol{\mu}, \boldsymbol{\sigma})$ 대비 표준화 거리(RMS z-거리)를 계산한다.
   $$s_c(\mathbf{x}) = \sqrt{\frac{1}{56}\sum_{d=1}^{56} \left(\frac{h_d(\mathbf{x}) - \mu_d}{\sigma_d}\right)^2}$$
4. 각 채널 점수 $s_c$를 채널 임계치 $\tau_c$로 나눈 배율 $r_c = s_c / \tau_c$ 중 최댓값 $S = \max_c r_c$을 최종 점수로 반환하며, **$S \ge 1.0$** 이면 이상으로 판정한다.

### 3.6 HOKO 주요 하이퍼파라미터 요약
> 각 파라미터의 상세 동작 원리·증감 효과·내부 구조 상수는 [4.2절](#42-hoko-dv-hoko-하이퍼파라미터)을 참고한다.

| 파라미터 | 기본값 | 허용 범위 | 한 줄 요약 |
| :--- | :---: | :---: | :--- |
| `epochs` | `20` | `1 ~ 1000` | 전체 정상 학습 데이터에 대한 다음 구간 예측 반복 횟수 |
| `lr` | `0.0001` (`1e-4`) | `(0, 1)` | `AdamW` 학습률 |
| `batchSize` | `4` | `1 ~ 64` | 1스텝당 함께 학습하는 정상 표본 수 |

---

## 4. 주요 하이퍼파라미터 상세 설명 및 튜닝 가이드

### 4.1 1D CNN ProtoNet 하이퍼파라미터

#### ① `epochs` (기본 `20`, 범위 `1 ~ 1000`)
- **개념 및 동작:** 에피소드 학습을 몇 에포크 반복할지 결정한다. ProtoNet은 1에포크당 고정 `n_iters = 20`회의 에피소드를 수행하므로 **총 가중치 업데이트 횟수는 `20 × epochs`**이다(기본 `20`이면 총 `400`스텝). 학습률 스케줄러(`CosineAnnealingWarmRestarts`)의 주기가 `T_0 = 25`이므로 25에포크마다 학습률이 초기값으로 리스타트된다.
- **값을 높일 때:** 정상 임베딩이 중심($\mathbf{c}$)에 더 촘촘하게 수렴해 미세 이상 감지 민감도가 올라간다. 다만 과도하게 높이면 학습 표본에만 과적합되어 정상 운전 중 미세한 부하·온도 변동에도 오탐이 발생할 수 있고, 학습 시간이 선형으로 증가한다.
- **값을 낮출 때:** 학습이 빠르지만 임베딩 군집이 덜 모여 검증 정상 거리가 넓어지고, 임계치가 지나치게 커져 실제 이상을 놓칠 수 있다.

#### ② `lr` — 학습률 (기본 `0.00005` = `5e-5`, 범위 `(0, 1)`)
- **개념 및 동작:** `AdamW` 옵티마이저가 1스텝마다 가중치를 이동시키는 보폭이다.
- **값을 높일 때:** 초반 수렴이 빨라지지만, ProtoNet 손실에 역수항($1/d$)이 포함되어 있어 학습률이 너무 크면(`1e-3` 이상) 임베딩 거리가 급격히 튀거나 진동·발산할 수 있다.
- **값을 낮출 때:** 학습 곡선이 안정적이지만, 기본 `20`에포크 안에 충분히 수렴하지 못할 수 있으므로 `epochs`를 함께 늘려야 한다. 실전에서는 `1e-5 ~ 2e-4` 범위가 안정적이다.

#### ③ `filters` (`n_filters`, 기본 `20`, 범위 `1 ~ 256`)
- **개념 및 동작:** 첫 번째 `Conv1d` 계층의 출력 채널 수다. 5단 블록을 거치며 채널이 `F → 2F → 4F → 8F → 16F`로 확장되므로, **최종 임베딩 벡터 차원은 `16 × filters`**(기본 `20 → 320`차원)가 된다.
- **값을 높일 때:** 복잡한 다중 주파수 피크나 미세한 스펙트럼 형태 차이를 표현하는 능력(모델 용량)이 커진다. 반면 파라미터 수와 CPU 연산량이 대략 `filters²`에 비례해 증가하고, 학습 데이터가 적은 환경에서는 과적합 위험이 커진다.
- **값을 낮출 때:** 모델이 가벼워지고 학습·추론 속도가 빨라지며 소량 표본에서도 과적합이 줄어든다(`12 ~ 16`). 다만 복잡한 설비 신호에서는 표현력이 부족해 정상과 이상을 잘 분리하지 못할 수 있다.

#### ④ `support` (`n_support`, 기본 `5`, 범위 `1 ~ 100`)
- **개념 및 동작:** 매 에피소드에서 임시 정상 중심(Prototype $\mathbf{c} = \frac{1}{n_s}\sum f_\theta(\mathbf{x}_i)$)을 계산하기 위해 뽑는 정상 표본 개수다.
- **값을 높일 때:** 한 에피소드에서 구한 중심 $\mathbf{c}$의 분산이 줄어 학습이 안정적이다. 단, 전체 학습 데이터가 적을 때 `support`가 너무 크면 매 에피소드마다 거의 같은 표본으로 중심을 만들게 되어 일반화 효과가 떨어진다.
- **값을 낮출 때:** 에피소드마다 중심이 달라져 일종의 정규화 효과가 생기지만, 너무 작으면(`1 ~ 2`) 정상 표본 1건의 노이즈에 중심이 크게 흔들려 학습이 불안정해진다.
- **제약 동작:** `support + query`가 학습 정상 데이터 건수보다 크면 내부에서 학습 데이터를 반복 복제(tiling)하여 에피소드를 채운다.

#### ⑤ `query` (`n_query`, 기본 `8`, 범위 `1 ~ 100`)
- **개념 및 동작:** 매 에피소드에서 중심 $\mathbf{c}$와의 거리 손실을 계산하는 평가 표본 수다. **정상 쿼리 `query`개 + `RandAugment` 가상 이상 쿼리 `query`개 = 총 `2 × query`개**가 손실에 참여한다(1에피소드 총 배치 크기 = `support + 2 × query`, 기본 `5 + 16 = 21`개).
- **값을 높일 때:** 미니배치 크기가 커지는 것과 같아 1스텝 기울기의 분산이 줄어들고 수렴이 매끄러워지지만, 스텝당 메모리·연산량이 늘어난다.
- **값을 낮출 때:** 스텝 속도는 빠르지만 가상 이상 증강의 무작위성 때문에 기울기가 흔들리기 쉽다.

#### ProtoNet 내부 고정 하이퍼파라미터 (코드 상수)
| 상수 | 값 | 설명 |
| :--- | :---: | :--- |
| `n_iters` | `20` | 1에포크당 생성하는 에피소드 수 |
| `RandAugment(n, m)` | `n=7`, `m=6` | 가상 이상 1건당 무작위 적용하는 증강 개수(`7`)와 강도(`6/10 = 0.6`) |
| `CosineAnnealingWarmRestarts` | `T_0 = 25` | 학습률이 최솟값까지 코사인 감쇠한 뒤 리스타트되는 에포크 주기 |
| `SPLIT_SEED` | `42` | 학습/검증 분할 및 가중치 초기화 재현용 난수 시드 |
| `VIB_THRESHOLD_FLOOR` | `0.05` | 진동 ProtoNet 채널 임계치 최소 하한 (미세 잡음 오탐 방지) |
| 임계치 안전 계수 | `×1.3`, `+6σ` | `max(P99.9×1.3, max×1.3, mean+6σ)`로 정상 변동 여유 확보 |

---

### 4.2 HOKO (DV-HOKO) 하이퍼파라미터

#### ① `epochs` (기본 `20`, 범위 `1 ~ 1000`)
- **개념 및 동작:** 전체 정상 학습 데이터를 몇 번 반복해 다음 구간(1~2스텝) 예측 오차(`forecast_loss`)를 최소화할지 정한다. 1에포크당 업데이트 횟수는 `ceil(N_train / batchSize)`이다.
- **값을 높일 때:** 4대역 Sinkhorn 혼합기와 Causal Transformer가 정상 설비의 회전 동역학을 더 정밀하게 학습해, 56차원 상태 분포(`base_mean`, `base_std`)가 또렷해진다. 단, HOKO는 1스텝당 15개 차수 × 29창 Transformer 연산을 수행하므로 ProtoNet 대비 학습 시간 증가 폭이 크다.
- **값을 낮출 때:** 동역학 예측이 충분히 수렴하지 않은 상태로 56차원 상태 분포를 잡게 되어 이상 변별력이 떨어질 수 있다.

#### ② `lr` — 학습률 (기본 `0.0001` = `1e-4`, 범위 `(0, 1)`)
- **개념 및 동작:** `AdamW` 옵티마이저가 `BalancedSubbandAttentionMixer`와 `DualViewKoopmanMoriField` 파라미터를 갱신하는 보폭이다.
- **값을 높일 때:** 적은 에포크(예: 15~20)에서도 예측 손실이 빠르게 내려간다(`1e-4 ~ 1e-3`). 다만 지나치게 크면(`5e-3` 이상) Sinkhorn 로짓이나 Transformer 기울기가 폭발해 `NaN/Inf`로 학습이 중단될 수 있다.
- **값을 낮출 때:** 안정적이지만 기본 `20`에포크에서는 학습량이 부족해 표현 변화가 미미할 수 있다.

#### ③ `batchSize` (기본 `4`, 범위 `1 ~ 64`)
- **개념 및 동작:** 1스텝에 묶어 역전파하는 정상 표본 수다(학습 표본 수보다 크면 자동으로 `len(train_env)`로 축소된다).
- **값을 높일 때:** 기울기 추정이 안정되고 CPU 벡터화 효율이 올라 1에포크 소요 시간이 줄어든다. 단, 표본 수가 적은(예: 20~30건) 상태에서 `batchSize`를 너무 키우면(예: `16 ~ 32`) 1에포크당 파라미터 업데이트가 1~2회뿐이라 `20`에포크 동안 총 업데이트 횟수가 부족해 미수렴할 수 있다.
- **값을 낮출 때:** 표본이 적어도 에포크당 업데이트 횟수가 충분히 확보되어 수렴이 잘 된다(예: 학습 24건, `batchSize=4` → 에포크당 6회 × 20 = 120회 업데이트).

#### HOKO 내부 고정 구조 파라미터 (`model_hoko.py`)
| 상수 | 값 | 의미 및 역할 |
| :--- | :---: | :--- |
| `ATOMS` | `32` | `rfft` 스펙트럼을 균등 분할하는 미세 주파수 대역 수 |
| `COORDS` | `256` | 대역별 포락선을 평균 축소하는 시간(좌표) 길이 (최소 입력 길이 = `COORDS × 2 = 512`) |
| `CARRIER_BANDS` | `4` | Sinkhorn 혼합기가 32개 미세 대역을 압축하는 핵심 캐리어 대역 수 |
| `harmonics` / `iterations` | `4` / `20` | 대역 위치 인코딩 푸리에 조화파 차수(11D 기저) 및 Sinkhorn-Knopp 균형화 반복 횟수 |
| `WINDOW` / `HOP` | `32` / `8` | 선택 DFT 슬라이딩 창 크기 및 이동 간격 (`(256 - 32)/8 + 1 = 29`개 창) |
| `SAMPLES_PER_UNIT` | `16` | 기준 회전 단위 샘플 수 (창 이동량 `hop_revolutions = 8/16 = 0.5`) |
| `modes` | `0.5 ~ 7.5` (15개) | 선택 DFT 및 Koopman 선형 회전 연산에 사용하는 0.5 간격 차수 모드 |
| `EMBEDDING_WIDTH` / `heads` / `FFN` | `48` / `4` / `96` | 1-Layer Pre-LN Causal Transformer의 모델 차원·어텐션 헤드 수·피드포워드 폭 |
| `field_width` / `forecast_horizons` | `12` / `2` | 동역학 상태 필드 디코더 차원 및 자기지도 예측 미래 구간 수($h=1, 2$) |
| `state_base` 차원 | `56` | 추론 z-거리 계산 대상 벡터 크기 (동역학 상태 `48` + 정적 `level`/`spread` `8`) |

---

### 4.3 학습 표본 규모별 권장 조합 및 증상별 조정

#### 표본 규모별 권장 시작값
| 학습 정상 표본 수 | 1D CNN ProtoNet 권장값 | HOKO 권장값 |
| :--- | :--- | :--- |
| **소량 (10 ~ 30건)** | `epochs=20`, `lr=5e-5`, `filters=16~20`, `support=5`, `query=5~8` | `epochs=20~30`, `lr=3e-4~1e-3`, `batchSize=4` |
| **표준 (50 ~ 150건)** *(기본)* | `epochs=20~30`, `lr=5e-5`, `filters=20`, `support=5~8`, `query=8` | `epochs=20~30`, `lr=1e-4~5e-4`, `batchSize=4~8` |
| **대량 (200 ~ 500건)** | `epochs=30~50`, `lr=5e-5`, `filters=24~32`, `support=10`, `query=12~16` | `epochs=20~30`, `lr=1e-4~3e-4`, `batchSize=8~16` |

#### 현장 증상별 조정 기준
- **정상 운전인데 오탐이 잦을 때:**
  1. 학습 데이터에 정상 운전 구간(부하 변동·온도 변화·회전수 편차 등)이 충분히 포함되었는지 먼저 확인하고 표본을 보강한다.
  2. ProtoNet은 `epochs`를 줄이거나 `filters`를 낮춰(`16`) 과적합을 완화하고, HOKO는 `epochs`를 과도하게 주지 않도록 조정한다.
  3. 모델 재학습 없이 민감도만 완화하려면 산출된 임계치(`threshold`, 배율 모델은 기본 `1.0`)를 `1.2 ~ 1.5` 수준으로 상향한다.
- **실제 이상인데 점수가 낮아 놓칠 때:**
  1. 학습 데이터에 이미 이상 징후가 섞여 있지 않은지 점검한다(정상 표본에 이상이 섞이면 임계치가 크게 부풀어 오른다).
  2. ProtoNet은 `epochs`를 `30 ~ 50`으로 늘리거나 `filters`를 `24 ~ 32`로 높여 표현력을 키운다.
  3. 진동 설비에서 고주파 충격·베어링 결함 등이 LPF 밖이거나 시간축 변조 형태라면 ProtoNet 대신 **HOKO**를 선택한다.
- **학습 시간이 너무 오래 걸릴 때:**
  - ProtoNet: `filters` 축소(`16`) → `epochs` 조정(`15 ~ 20`).
  - HOKO: `batchSize` 상향(`8 ~ 16`) → `epochs` 조정(`15 ~ 20`), 학습 표본 수는 대표 정상 구간 `50 ~ 150`건으로 정선.

---

## 5. 두 알고리즘 비교 및 선택 기준

| 비교 항목 | 1D CNN One-Class ProtoNet | HOKO (DV-HOKO) |
| :--- | :--- | :--- |
| **핵심 학습 방식** | 정상 + `RandAugment` 가상 이상 대조 학습 | 정상 신호만으로 다음 구간(1~2스텝) 자기지도 예측 |
| **입력 형태 (초음파)** | 320빈 FFT 스펙트럼 | 320빈 FFT 스펙트럼 → 512점 선형 보간 |
| **입력 형태 (진동)** | 필터·보정이 적용된 $\log_{10}$ Welch PSD (64~512칸) | 필터 없는 DC 제거 **g 환산 원시 파형** ($\ge 512$샘플) |
| **이상 점수 정의** | 임베딩과 정상 중심(Prototype)의 L2 거리<br>*(진동은 채널별 거리/임계치 배율)* | 56차원 동역학 상태 벡터의 정상 분포 대비 RMS z-거리 배율 |
| **주요 파라미터** | `epochs`, `lr`, `filters`, `support`, `query` | `epochs`, `lr`, `batchSize` |
| **강점** | - 특정 주파수 피크 출현·대역 에너지 상승 탐지에 직관적<br>- 필터(HPF/LPF/Notch)로 관심 대역만 골라 학습 가능<br>- 학습·추론 속도가 빠르고 가벼움 | - 가상 이상 증강 가정에 의존하지 않음<br>- 시간축 충격·포락선 변조·위상 불일치(베어링 결함 등)에 강함<br>- 진폭 변화와 동역학 패턴 변형을 56D 상태로 동시 포착 |
| **제약 사항** | - 진동은 LPF 차단 주파수 위쪽 고주파 정보를 버림<br>- 가상 이상 패턴과 무관한 미세 위상 변화는 둔감할 수 있음 | - 진동 학습·추론 시 샘플링 속도($F_s$) 일치 및 512샘플 이상 필수<br>- 32대역 포락선 + Transformer 연산으로 CPU 비용이 더 큼 |

### 현장 적용 시 선택 가이드
- **1D CNN ProtoNet이 유리한 경우:**
  - 초음파 누설·아크처럼 **특정 주파수 대역의 스펙트럼 피크/형태 변화**가 핵심인 설비
  - 진동에서 **특정 필터(HPF/LPF/Notch) 범위** 안의 스펙트럼 변화만 감시하고 싶거나, 학습·추론 속도가 중요한 경우
- **HOKO가 유리한 경우:**
  - 베어링·기어박스·회전체처럼 **전 대역 포락선 변조, 주기적 충격, 위상 불일치**가 초기 고장 징후로 나타나는 진동 설비
  - 가상 이상 증강 없이 **순수 정상 동역학 기준에서의 이탈**을 정밀하게 감지하고 싶고, $F_s$가 일정하며 512샘플 이상이 확보되는 경우

---

## 6. 플랫폼 안에서의 동작

### 6.1 역할 분담

```mermaid
flowchart LR
    UI["화면<br/>진단모델 · 장치 관리 · 센서 현황"]
    Spring["spring-api (Java)<br/>• 학습 데이터 선택·검증<br/>• 전처리(특징 배열 생성)<br/>• 자동 추론 작업 · 결과 저장 · 알람 판정"]
    AI["sensor-ai (Python)<br/>• 학습 · 추론 계산만<br/>• 모델 파일 저장<br/>• DB 접근 없음"]
    DB[("MariaDB<br/>ai_model · ai_model_packet<br/>ai_infer · device_active_model")]
    Files[("/data/models<br/>.ckpt · _prototype.npy")]

    UI --> Spring
    Spring -->|"특징 배열(float32) + 학습 설정"| AI
    AI -->|"모델 파일 키 · 점수 · 채널별 상세"| Spring
    Spring --> DB
    AI --> Files
```

- **전처리는 전부 Java(`backend-spring/.../dsp/VibFeatures`)가 한다.** `sensor-ai`에는 필터·PSD 같은 신호처리 코드가 없고, 받은 배열로 학습·추론만 한다. 같은 계산이 두 언어에 중복되지 않게 하기 위한 결정이다.
- `sensor-ai`는 DB에 접속하지 않는다. 학습 결과·추론 결과는 Spring이 받아서 기록한다. 그래서 AI 서버가 멈춰도 수집·분석·통계·현장 감시는 계속 동작한다(수동 학습·추론만 실패하고, 자동 추론은 복구 뒤 밀린 데이터를 이어서 처리).
- `sensor-ai`는 모델 파일에 기록된 구조 이름(`arch`)으로 엔진을 고른다.

| 구조 이름 (`ai_model.model_arch`) | 도메인 | 알고리즘 | 코드 |
| :--- | :--- | :--- | :--- |
| `ultra_cnn_protonet` | 초음파 | ProtoNet | `sensor-ai/app/ai/model_ultrasonic_cnn.py` |
| `vib_protonet` | 진동 (PIEZO · ADXL) | ProtoNet + SpatialAttention1D | `model_vibe_cnn.py` |
| `ultra_hoko` / `vib_hoko` | 초음파 / 진동 | HOKO | `model_hoko.py`, `hoko_field.py`, `engine_hoko.py` |

### 6.2 학습 흐름

```mermaid
sequenceDiagram
    participant UI as 진단모델 화면
    participant Spring as spring-api
    participant AI as sensor-ai
    participant DB as MariaDB

    UI->>Spring: 학습 요청 (표본 목록, 알고리즘, 학습 설정)
    Spring->>DB: 표본 조회 · 권한 확인 · 학습 중인 모델이 있으면 409
    Spring->>Spring: 모델 전처리 스냅샷으로 특징 배열 생성 (진동은 정지 표본 제외)
    Spring->>DB: ai_model(status=training) + ai_model_packet(학습 표본 고정)
    Spring->>AI: POST /internal/ai/train
    AI-->>Spring: 202 접수
    loop 3초마다
        Spring->>AI: GET /internal/ai/train/{id}
    end
    AI-->>Spring: 완료 (모델 파일 키, 임계치, 점수 통계)
    Spring->>DB: ai_model 갱신 (ready / failed)
```

- **표본 단위**: 초음파·PIEZO는 패킷 1건, ADXL은 X·Y·Z가 모두 모인 세트(`set_key`) 1개.
- **표본 수**: 최소 5건, 최대 500건. 진동은 정지 표본을 뺀 뒤 5건 이상이어야 한다.
- **동시 학습 1건**: 학습은 한 번에 하나만 돈다. 진행 중이면 새 요청은 `409`로 거절되고, 화면에서 취소하면 학습 프로세스를 즉시 종료한다.
- **학습 표본 보호**: `ai_model_packet`에 기록된 패킷은 보관 기간이 지나도 삭제되지 않는다. ADXL은 세트의 3개 패킷을 모두 기록해 일부 축만 지워지는 일을 막는다.
- **통계 제외와 연동**: 통계에서 제외한 구간·패킷·세트(점검·이상치·센서 이동 전)는 학습 데이터 목록에서 기본으로 숨겨진다("통계 제외 데이터 숨기기"). 이상 구간이 학습에 섞이면 임계치가 커져 실제 이상을 놓치므로, 학습 전에 이 기능으로 걸러 두는 것을 권장한다.

### 6.3 전처리 스냅샷 (학습과 추론의 입력을 같게 유지)

진동 스펙트럼은 샘플링 속도, 필터, 창함수, MEMS 보정 설정에 따라 크게 달라진다. 그래서 **학습할 때 쓴 전처리 설정을 `ai_model.preprocess_config`에 고정 저장**하고, 그 모델로 추론할 때는 전역 설정이 바뀌었더라도 **항상 모델에 저장된 설정으로** 특징을 만든다.

| 구조 | 저장되는 전처리 설정 | 내용 |
| :--- | :--- | :--- |
| `vib_protonet` | 활성 통계 기준(필터·창함수·MEMS 보정) + 주파수 격자 | DC 제거 → HPF/LPF/Notch → 창함수 → g 환산(ADXL `g_per_lsb`·MEMS 감도 보정, PIEZO `vmax/amax/감도`) → Welch PSD → `0..fMax` 균등 격자 평균 → `log10(max(v, 1e-12))` |
| `vib_hoko` | `fsHz`, `samples`, `gPerCount` + 정지 판정용 설정 | DC 제거 + g 환산 원시 파형 (필터·MEMS 보정 없음) |
| `ultra_hoko` | `input: ultrasonic_m320`, `resampleTo: 512` | 320빈 스펙트럼을 512점으로 선형 보간 |
| `ultra_cnn_protonet` | — | 320빈 스펙트럼 그대로 |

`vib_protonet` 격자 결정 규칙:
- `fMax` = LPF가 켜져 있고 나이퀴스트보다 낮으면 LPF 주파수, 아니면 나이퀴스트.
- 칸 수 = 원래 주파수 칸 수와 512 중 작은 값(16의 배수, 최소 64).
- Welch 세그먼트 = `[256, 512, 1024, 2048, 4096]` 중 `fMax` 안 칸 수가 128 이상이 되는 가장 작은 값(없으면 패킷 전체). 예: ADXL 3200 Hz × 512샘플 → 패킷 전체·160칸, PIEZO 25600 Hz × 8192샘플(LPF 1000 Hz) → 4096·160칸.
- 전처리 엔진 버전(`VibFeatures.VERSION`, 현재 `1`)을 스냅샷에 함께 남긴다. 버전이 다른 진동 모델은 추론을 거부한다(오류). 따라서 전처리 계산을 바꿔 버전을 올리면 **기존 진동 모델은 모두 다시 학습**해야 한다.

### 6.4 모델 적용과 자동 추론

| 구분 | 초음파 | 진동 (PIEZO · ADXL) |
| :--- | :--- | :--- |
| 적용 단위 | 장치 1대에 모델 1개 (`device.active_model_id`) | 장치 1대에 PIEZO용·ADXL용 각각 (`device_active_model`) |
| 적용 모델이 없을 때 | **기본 모델**(`default`)로 추론 ([7장](#7-기본-모델)) | 추론하지 않음 (설비마다 정상 스펙트럼이 달라 공용 모델을 두지 않음) |
| 적용 모델을 삭제하면 | 기본 모델로 돌아감 | 적용 해제 (자동 추론·AI 알람 꺼짐) |
| 자동 추론 작업 | `AutoInferJob` (생존 신호 `auto_infer`) | `VibAutoInferJob` (생존 신호 `auto_infer_vib`) |
| 정지 구간 처리 | 없음 | 3축 합성 속도 SRSS가 `minSrssMmS` 미만이면 추론하지 않고 `idle`로 셈 |
| 미완성 ADXL 세트 | — | 3축이 모일 때까지 최대 `incompleteGraceS`(120초) 기다린 뒤 건너뜀 |

자동 추론 공통 동작:
- 2초마다(`AUTO_INFER_POLL_S`) 커서 이후 새 패킷을 최대 20건(`AUTO_INFER_BATCH_SIZE`) 읽는다. 초당 10건(`AUTO_INFER_MAX_PER_SEC`)을 넘지 않는다.
- 막 저장된 패킷이 커밋 순서 때문에 빠지지 않도록, 저장된 지 3초(`STABLE_WINDOW_S`)가 지난 패킷만 읽는다.
- 결과(`ai_infer`) 기록과 커서 전진은 같은 트랜잭션이다.
- 오류 처리: 모델 파일이 없거나 입력이 맞지 않는 영구 오류(`400`·`404`)는 그 데이터를 건너뛴다. `sensor-ai` 일시 장애(시간 초과·워커 종료·학습 중 혼잡)는 커서를 멈추고 다음 주기에 다시 시도한다.
- 장치별 자동 추론 켜기/끄기가 있고, 진동은 전역 설정 `enabled`로 전체를 끌 수 있다.

### 6.5 결과 저장과 현장 알람

- 추론 결과는 `ai_infer`에 남는다. 진동과 HOKO는 채널별 점수·임계치·배율이 `detail_json`에 `{"channels": {"X": {"score", "threshold", "ratio"}, ...}}` 형태로 함께 저장된다.
- **초음파**: 최신 자동 추론이 이상이면 센서 현황 상태가 바로 `alarm`이 된다.
- **진동**: ISO 20816-3 물리 기준(SRSS)이 우선이고, AI는 보조 지표다.
  - 최근 24시간 안에서 연속 이상 횟수가 `alarmStreak`(기본 2) 이상이면 AI 지표가 `over`가 되고, ISO가 위험·경고가 아니어도 상태를 `ai_warn`으로 올린다. 1회 이상이면 `watch`.
  - 단발 오탐을 연속 조건으로 흡수하고, AI가 ISO 판정을 덮어쓰지 않게 하기 위한 규칙이다.
  - 진동 상태 우선순위: `alarm > lost > warn > ai_warn > caution > good > ok`.
- 상태가 바뀌면(처음 추론 포함) 현장 감시 작업이 60초 주기를 기다리지 않고 바로 다시 판정한다.

### 6.6 임계치 조정과 설정값

- **임계치 조정**: 진단모델 › 모델 관리에서 모델별 임계치를 바꿀 수 있다(`PATCH /api/models/{id}/threshold`). 기본 모델은 관리자만, 학습 중인 모델은 바꿀 수 없다. 재학습 없이 오탐을 줄이고 싶을 때 쓴다([4.3절](#43-학습-표본-규모별-권장-조합-및-증상별-조정)).
- **진동 자동 추론 설정** (`app_setting.auto_infer_vib`, 화면: 진단모델 › 모델 관리, 수정은 관리자)

| 키 | 기본값 | 의미 |
| :--- | :---: | :--- |
| `enabled` | `true` | 진동 자동 추론 전체 켜기/끄기 |
| `minSrssMmS` | `0.3` | 이 값(mm/s) 미만은 설비 정지로 보고 학습·자동 추론에서 제외. `0`이면 정지 판정을 쓰지 않음 |
| `incompleteGraceS` | `120` | ADXL 세트의 나머지 축을 기다리는 시간(초) |
| `alarmStreak` | `2` | `ai_warn`으로 올리는 연속 이상 횟수 |

- **서버 환경변수** (`spring-api`): `AUTO_INFER_ENABLED`(자동 추론 작업 켜기, 기본 `true`), `AUTO_INFER_POLL_S`(2), `AUTO_INFER_BATCH_SIZE`(20), `AUTO_INFER_MAX_PER_SEC`(10), `STABLE_WINDOW_S`(3).
- **서버 환경변수** (`sensor-ai`): `OMP_NUM_THREADS`·`MKL_NUM_THREADS`(기본 2, 학습·추론 CPU 스레드 수). 학습 프로세스는 낮은 우선순위(`nice +10`)로 돌아 추론을 방해하지 않는다.

---

## 7. 기본 모델

- **파일**: `sensor-ai/default_model/default.ckpt`, `default_prototype.npy`. 기동할 때 `/data/models/`로 복사되며 삭제할 수 없다.
- **구조**: 초음파 ProtoNet(`ultra_cnn_protonet`).
- **출처**: 기존 시스템 `sensor-program/web_ultrasonic/models/default.ckpt`와 **같은 파일**이다(해시 일치). 어떤 설비·기간의 데이터로 학습했는지는 기존 시스템에도 기록이 없다. **(확인 필요)**
- **쓰임**: 초음파 장치에 모델을 적용하지 않았을 때만 자동 추론에 쓰인다. 진동에는 기본 모델이 없다.
- **권장**: 기본 모델은 설치 직후 동작 확인용으로 보고, 현장 설비의 정상 데이터가 모이면 설비별 모델을 학습해 적용한다.

---

## 8. 검증 결과와 한계

### 8.1 지금까지 확인한 것 (모의 데이터)

아래는 E2E 검증 스크립트(`deploy/verify_phase_e.py`, `deploy/verify_hoko.py`)가 **정상·이상 신호를 인위적으로 만들어** 확인한 결과다. 실제 고장 데이터로 측정한 탐지율·오탐률이 아니다.

| 항목 | 정상 표본 점수 | 이상 표본 점수 |
| :--- | :--- | :--- |
| 초음파 HOKO | 0.18 | 18.3 |
| ADXL HOKO | 최대 0.55 | 6.76 (X축) |
| PIEZO HOKO | 0.69 | 37.7 |
| 진동 ProtoNet | 정상 < 1 (단, 아래 단발 오탐 1건) | ≥ 1, 이상 축 기여 확인 |

- 진동 ProtoNet: 모의 ADXL 정상 30세트 중 1세트가 배율 1.35로 단발 오탐. 검증용 정상 표본이 적으면(약 6건) 임계치의 꼬리 추정이 불안정하다. → **정상 50세트 이상 학습, `alarmStreak ≥ 2` 유지**를 권장하는 근거.
- 학습 시간(`sensor-ai` 2스레드, 30건 · 20 epoch): 초음파 HOKO 약 3초, ADXL 3축 HOKO 약 8초, PIEZO 8192샘플 HOKO 약 3초.
- 그 밖에 학습 취소, 정지 표본 제외, 자동 추론 → `ai_warn` 승격까지 E2E로 확인했다.

### 8.2 알려진 한계
- **실제 고장 데이터 검증 없음**: 현장 고장 사례로 탐지율·오탐률·조기 탐지 시점을 측정한 결과가 아직 없다. 실제 고장 데이터가 생기면 이 절에 추가한다.
- **고장 종류를 구분하지 못함**: "평소와 다름"만 판정한다. 원인 분석은 데이터 분석 화면(FFT·PSD·속도 이력)으로 사람이 한다.
- **정상 데이터 품질에 민감함**: 학습 데이터에 이상이 섞이면 임계치가 커져 둔감해지고, 정상 운전 조건(부하·온도·회전수)을 충분히 담지 못하면 오탐이 늘어난다.
- **운전 조건 변화를 스스로 따라가지 않음**: 모델은 학습 시점의 정상만 안다. 자동 재학습 기능은 없다.
- **HOKO 입력 조건**: 진동 HOKO는 학습·추론 표본의 샘플링 속도가 같아야 하고 512샘플 이상이어야 한다. 센서 설정을 바꾸면 기존 HOKO 모델로는 추론할 수 없다.

### 8.3 재학습이 필요한 경우
- 센서를 다른 설비나 위치로 옮겼을 때: 장치 관리의 "센서 이동 초기화"로 이전 데이터를 통계·학습 목록에서 분리한 뒤, 새 위치의 정상 데이터로 다시 학습한다.
- 센서 설정(샘플링 속도·샘플 수·필터)이나 통계 보정 기준을 바꿨을 때: 진동 ProtoNet은 모델 스냅샷으로 계속 추론되지만 새 설정과 어긋나므로 재학습을 권장한다. HOKO는 샘플링 속도가 바뀌면 재학습이 필수다.
- 설비 정비·부품 교체·운전 조건 변경 뒤 오탐이 계속될 때.
- 계절에 따라 부하·온도가 크게 달라지는 설비에서 오탐 또는 미탐이 늘어날 때.

---

## 9. 알고리즘 출처와 참고문헌

### 9.1 코드 출처
- 두 알고리즘의 모델 코드는 기존 시스템의 AI 서버(`ai_server`)에서 이식했다. 진동 CNN은 초음파 CNN에 SpatialAttention1D를 더한 구조이고, HOKO는 `model_vibe_hoko.py`(VERSION 2)·`hoko_field.py`를 `sensor-ai/app/ai/`로 옮기고 학습 루프(`diag_train.train_hoko`)를 `engine_hoko.py`로 재구성했다.
- 에피소드 샘플러 이름 `KAERIBatchSampler`는 기존 코드에서 그대로 가져온 이름이다.
- **확인 필요**: 기존 AI 서버 코드와 HOKO 알고리즘의 원 작성자·기관, 외부 공동연구 여부, 사용·배포 조건. 외부 기관 코드나 연구 결과라면 사용 범위를 확인해 이 절에 적는다.

### 9.2 기반 개념 참고문헌
아래는 이 구현이 바탕으로 삼은 공개된 개념이다. HOKO 전체 구성(32대역 포락선 + Sinkhorn 혼합 + Koopman-Mori 3-View + Causal Transformer)은 아래 개념들을 조합한 것으로, 같은 이름의 공개 논문은 확인되지 않았다.

| 개념 | 쓰인 곳 | 참고문헌 |
| :--- | :--- | :--- |
| Prototypical Networks | ProtoNet 중심점·거리 학습 | J. Snell, K. Swersky, R. Zemel, "Prototypical Networks for Few-shot Learning", NeurIPS 2017 |
| RandAugment | 가상 이상 합성 (`n`, `m` 조합 방식) | E. D. Cubuk, B. Zoph, J. Shlens, Q. V. Le, "RandAugment: Practical Automated Data Augmentation with a Reduced Search Space", CVPR Workshops 2020 |
| 시계열 증강 (jitter, scaling, magnitude/time warp) | 가상 이상 변형 연산 | T. T. Um et al., "Data Augmentation of Wearable Sensor Data for Parkinson's Disease Monitoring using Convolutional Neural Networks", ICMI 2017 |
| 시계열 증강 (window slicing/warping) | 가상 이상 변형 연산 | A. Le Guennec, S. Malinowski, R. Tavenard, "Data Augmentation for Time Series Classification using Convolutional Neural Networks", ECML/PKDD Workshop AALTD 2016 |
| Koopman 연산자 | HOKO 선형 위상 진화 | B. O. Koopman, "Hamiltonian Systems and Transformation in Hilbert Space", PNAS 17(5), 1931 |
| Mori-Zwanzig 형식론 | HOKO 혁신·기억항 | H. Mori, "Transport, Collective Motion, and Brownian Motion", Prog. Theor. Phys. 33(3), 1965 · R. Zwanzig, "Memory Effects in Irreversible Thermodynamics", Phys. Rev. 124, 1961 |
| Sinkhorn-Knopp 행렬 균형화 | HOKO 대역 혼합기 | R. Sinkhorn, P. Knopp, "Concerning Nonnegative Matrices and Doubly Stochastic Matrices", Pacific J. Math. 21(2), 1967 |
| Transformer (Causal Mask) | HOKO 시퀀스 인코더 | A. Vaswani et al., "Attention Is All You Need", NeurIPS 2017 |
| Welch PSD | 진동 ProtoNet 입력 | P. D. Welch, "The Use of Fast Fourier Transform for the Estimation of Power Spectra", IEEE Trans. Audio Electroacoust. 15(2), 1967 |
| ISO 20816-3 | 진동 물리 기준 (AI와 함께 쓰는 알람) | ISO 20816-3:2022, Mechanical vibration — Measurement and evaluation of machine vibration — Part 3 |
