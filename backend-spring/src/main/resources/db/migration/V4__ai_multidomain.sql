-- Phase E: 진동 AI 확장 (초음파 + 진동 PIEZO·ADXL 멀티도메인)
-- 설계: docs/통합-설계-보완사항.md 5.2절. 기존 초음파 데이터·모델·API와 100% 하위 호환.
--
-- 설계 초안과 다른 점(구현하며 정한 것):
--   * 센서 하위유형은 새 sensor_subtype 대신 기존 ai_model.sensor_type(ULTRASONIC/PIEZO/ADXL)을 그대로 쓴다.
--   * 장치별 진동 모델 지정은 도메인이 아니라 센서 종류(PIEZO/ADXL) 단위다. 한 장치가 PIEZO·ADXL을 모두 보낼 수 있고
--     ADXL 3축 모델은 PIEZO 1축 데이터를 추론할 수 없기 때문이다.
--   * 초음파는 기존 device.active_model_id·auto_infer_enabled를 그대로 쓴다(검증된 경로 유지).
--     device_active_model은 진동(PIEZO·ADXL) 지정만 담는다. 진동은 기본 모델이 없어 행이 없으면 진동 추론을 하지 않는다.

-- 1) ai_model: 도메인·모델 구조·전처리 불변 스냅샷·특징 메타
ALTER TABLE ai_model
    ADD COLUMN sensor_domain     VARCHAR(24) NOT NULL DEFAULT 'ultrasonic'         AFTER file_key,
    ADD COLUMN model_arch        VARCHAR(32) NOT NULL DEFAULT 'ultra_cnn_protonet' AFTER sensor_domain,
    ADD COLUMN preprocess_config JSON        NULL COMMENT '학습 시점 전처리 설정 불변 스냅샷(진동: 필터·창·PSD·g 환산·주파수 격자)' AFTER params,
    ADD COLUMN feature_meta      JSON        NULL COMMENT '채널·채널별 임계치·학습/검증 건수 등 sensor-ai 학습 결과 메타' AFTER preprocess_config,
    ADD CONSTRAINT chk_ai_model_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration')),
    ADD CONSTRAINT chk_ai_model_stype  CHECK (sensor_type IN ('ULTRASONIC', 'PIEZO', 'ADXL')),
    ADD KEY idx_ai_model_domain (sensor_domain, status, id);

-- 2) ai_model_packet: ADXL 3축 세트 단위 학습. X·Y·Z 3개 packet_id를 같은 set_key로 모두 기록해
--    보관 삭제(RetentionJob)가 학습 세트의 일부 축만 지우지 않게 한다(학습 패킷은 보관 삭제에서 제외됨).
ALTER TABLE ai_model_packet
    ADD COLUMN set_key VARCHAR(80) NULL AFTER packet_id,
    ADD KEY idx_amp_set_key (model_id, set_key);

-- 3) ai_infer: 도메인·세트 키·채널별 설명(detail_json)
--    ADXL 세트 추론의 packet_id는 세트에서 마지막에 들어온 축 패킷(대표)이다.
ALTER TABLE ai_infer
    ADD COLUMN sensor_domain VARCHAR(24) NOT NULL DEFAULT 'ultrasonic' AFTER model_id,
    ADD COLUMN set_key       VARCHAR(80) NULL AFTER packet_id,
    ADD COLUMN detail_json   JSON        NULL COMMENT '예: {"channels":{"X":{"score":..,"threshold":..,"ratio":..}}}' AFTER anomaly,
    ADD CONSTRAINT chk_ai_infer_domain CHECK (sensor_domain IN ('ultrasonic', 'vibration')),
    ADD KEY idx_ai_infer_mac_domain (mac, sensor_domain, source, id DESC),
    ADD KEY idx_ai_infer_set_key (set_key);

-- 4) 장치·센서 종류별 진동 모델 지정 + 자동 추론 스위치
CREATE TABLE device_active_model (
    mac                VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    sensor_type        VARCHAR(20) NOT NULL,
    model_id           BIGINT      NOT NULL,
    auto_infer_enabled BOOLEAN     NOT NULL DEFAULT TRUE,
    updated_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (mac, sensor_type),
    KEY idx_dam_model (model_id),
    CONSTRAINT chk_dam_mac    CHECK (mac = UPPER(mac)),
    CONSTRAINT chk_dam_stype  CHECK (sensor_type IN ('PIEZO', 'ADXL')),
    CONSTRAINT fk_dam_device  FOREIGN KEY (mac)      REFERENCES device(mac)  ON DELETE CASCADE,
    CONSTRAINT fk_dam_model   FOREIGN KEY (model_id) REFERENCES ai_model(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5) 현장 감시 이중 알람: 진동 AI 판정을 ISO SRSS 알람(alarm)과 별도 지표로 보관
--    ai: na(진동 AI 없음) · good(정상) · watch(최근 이상, 연속 횟수 미달) · over(연속 N회 이상 → state 'ai_warn')
ALTER TABLE device
    ADD COLUMN last_vib_infer_id BIGINT NULL COMMENT '마지막 진동 자동 추론 ID 캐시' AFTER last_auto_infer_id;
ALTER TABLE site_state
    ADD COLUMN ai VARCHAR(20) NOT NULL DEFAULT 'na' AFTER alarm;
ALTER TABLE site_state_history
    ADD COLUMN ai VARCHAR(20) NOT NULL DEFAULT 'na' AFTER alarm;

-- 6) 진동 자동 추론 커서는 현재 시점부터 시작한다(배포 직후 과거 패킷 전체를 몰아서 추론하지 않게).
INSERT INTO worker_cursor (cursor_key, through_id)
SELECT 'auto_infer_vib', COALESCE(MAX(id), 0) FROM packet
ON DUPLICATE KEY UPDATE through_id = through_id;
