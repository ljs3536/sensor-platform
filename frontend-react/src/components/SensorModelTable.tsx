/**
 * 센서(MAC)별 자동 추론 모델 지정 표와, 자동 추론을 하지 않는 이유 안내.
 * - 사용처: 진단모델 화면(`ModelsPage` 초음파 · `VibModelsPanel` 진동)의 모델 관리 탭 / 데이터 확인 탭.
 * - 진동은 센서·종류(ADXL/PIEZO)마다 1행이고 공용 모델이 없다. 초음파는 고르지 않으면 공용 기본 모델을 쓴다.
 * - 주요 API: `GET /api/models`, `PUT /api/devices/{mac}/vib-model`, `PUT /api/devices/{mac}/active-model`.
 */
import { api } from "../api/client";
import type { AiModel, Device, ModelStatus } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { deviceLabel } from "../lib/format";
import { isUltra, sensorKind } from "../lib/devices";
import { Empty, ErrorBox, Help, useAction, useLoad } from "./ui";

type VibType = "PIEZO" | "ADXL";
type SensorType = VibType | "ULTRASONIC";

/** 새로 들어오는 데이터를 자동으로 판정하지 않는 이유. 판정 중이면 null. */
function whyNotInferred(d: Device, type: SensorType, status: ModelStatus | null): string | null {
  const name = deviceLabel(d.displayName, d.mac);
  if (type === "ULTRASONIC") {
    if (status && !status.autoInferEnabled) return "전체 자동 추론이 꺼져 있습니다(모델 관리 탭).";
    if (!d.autoInferEnabled) return `${name}의 자동 추론이 꺼져 있습니다(모델 관리 탭).`;
    if (!d.activeModelId && !d.displayName.trim()) return "표시 이름이 없는 센서는 공용 모델로 판정하지 않습니다. 이름을 등록하거나 모델 관리 탭에서 이 센서의 모델을 적용하세요.";
    return null;
  }
  const cur = d.vibModels?.[type];
  if (status?.vibAutoInfer && !status.vibAutoInfer.enabled) return "진동 전체 자동 추론이 꺼져 있습니다(모델 관리 탭).";
  if (!cur) return `${name}에 적용한 ${type} 모델이 없습니다. 모델 관리 탭에서 적용하세요.`;
  if (!cur.autoInferEnabled) return `${name}의 ${type} 자동 추론이 꺼져 있습니다(모델 관리 탭).`;
  return null;
}

/** 데이터 확인 탭 위 한 줄: 지금 어떤 모델로 자동 판정하는지, 아니면 왜 하지 않는지. */
export function AutoInferNote({ device, type, status }: { device: Device; type: SensorType; status: ModelStatus | null }) {
  const why = whyNotInferred(device, type, status);
  if (why) {
    return (
      <div className="note">
        <b>자동 판정 안 함</b> · {why}
      </div>
    );
  }
  const model = type === "ULTRASONIC" ? device.activeModelName || "공용 기본 모델" : device.vibModels?.[type]?.modelName;
  const idle = type === "ULTRASONIC" ? 0 : status?.vibAutoInfer?.minSrssMmS || 0;
  return (
    <div className="muted small">
      자동 판정 모델: &apos;{model}&apos;
      <Help>
        <p>새로 들어오는 데이터를 이 모델로 자동 판정합니다.</p>
        {idle > 0 && <p>진동이 약한 데이터(SRSS {idle} mm/s 미만)는 설비 정지로 보고 판정하지 않습니다.</p>}
        <p>모델을 적용하기 전에 받은 데이터는 추론 테스트 탭에서 판정하세요.</p>
      </Help>
    </div>
  );
}

interface Row {
  device: Device;
  type: SensorType;
  modelId: number;
  modelName: string;
  enabled: boolean;
  options: AiModel[];
}

/** 센서마다 적용 모델을 고르는 표. 고르면 바로 저장한다. */
export function SensorModelTable({ domain, devices, onChanged }: { domain: "vibration" | "ultrasonic"; devices: Device[]; onChanged: () => void }) {
  const { canOperate } = useAuth();
  const { busy, run } = useAction();
  // 모델을 만들거나 지우거나 이름을 바꾸면 부모가 장치 목록도 다시 읽으므로 그때 함께 갱신한다.
  const models = useLoad((signal) => api.get<{ items: AiModel[] }>(`/api/models?domain=${domain}`, { signal }), [domain, devices.map((d) => d.mac + JSON.stringify(d.vibModels) + d.activeModelId).join()]);
  const ready = (models.data?.items || []).filter((m) => m.status === "ready" && !m.isDefault);
  const vib = domain === "vibration";

  const rows: Row[] = devices.flatMap((d): Row[] => {
    const own = ready.filter((m) => m.mac === d.mac);
    if (!vib) return [{ device: d, type: "ULTRASONIC", modelId: d.activeModelId || 0, modelName: d.activeModelName || "", enabled: d.autoInferEnabled, options: own }];
    return (["ADXL", "PIEZO"] as VibType[])
      .filter((t) => (!isUltra(sensorKind(d)) && sensorKind(d) === t) || d.vibModels?.[t] || own.some((m) => m.sensorType === t))
      .map((t) => {
        const cur = d.vibModels?.[t];
        return { device: d, type: t, modelId: cur?.modelId || 0, modelName: cur?.modelName || "", enabled: cur ? cur.autoInferEnabled : true, options: own.filter((m) => m.sensorType === t) };
      });
  });

  const save = (r: Row, modelId: number, enabled: boolean) => {
    const mac = encodeURIComponent(r.device.mac);
    void run(
      () =>
        vib
          ? api.put(`/api/devices/${mac}/vib-model`, { sensorType: r.type, modelId: modelId || null, autoInferEnabled: enabled })
          : api.put(`/api/devices/${mac}/active-model`, { activeModelId: modelId || null, autoInferEnabled: enabled }),
      `${deviceLabel(r.device.displayName, r.device.mac)}의 모델 설정을 저장했습니다.`,
    ).then(onChanged);
  };

  return (
    <section className="card">
      <header className="card-head">
        <h2>
          센서별 적용 모델
          <Help>
            <p>센서(MAC)마다 자동 판정에 쓸 모델을 따로 고릅니다. 바꾸면 바로 저장되고, 그 뒤에 들어온 데이터부터 적용됩니다.</p>
            <p>그 센서의 데이터로 만든 모델만 고를 수 있습니다.</p>
          </Help>
        </h2>
      </header>
      <ErrorBox error={models.error} onRetry={models.reload} />
      <div className="table-wrap" style={{ maxHeight: 420 }}>
        <table className="data">
          <thead>
            <tr>
              <th>센서</th>
              <th>종류</th>
              <th>적용 모델</th>
              <th>자동 판정</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => {
              const empty = vib && !r.options.length && !r.modelId;
              return (
                <tr key={`${r.device.mac}|${r.type}`}>
                  <td>{deviceLabel(r.device.displayName, r.device.mac)}</td>
                  <td>{vib ? r.type : "초음파"}</td>
                  <td>
                    <select aria-label={`${r.device.mac} ${r.type} 적용 모델`} value={r.modelId} disabled={!canOperate || busy || empty} onChange={(e) => save(r, Number(e.target.value), r.enabled)} style={{ minWidth: 220 }}>
                      <option value={0}>{vib ? (empty ? "만든 모델 없음" : "적용 안 함") : "공용 기본 모델"}</option>
                      {r.options.map((m) => (
                        <option key={m.id} value={m.id}>
                          {m.name}
                        </option>
                      ))}
                      {!!r.modelId && !r.options.some((m) => m.id === r.modelId) && <option value={r.modelId}>{r.modelName || `#${r.modelId}`}</option>}
                    </select>
                  </td>
                  <td>
                    <label className="check">
                      <input type="checkbox" checked={r.enabled && (!vib || !!r.modelId)} disabled={!canOperate || busy || (vib && !r.modelId)} onChange={(e) => save(r, r.modelId, e.target.checked)} />
                      켜기
                    </label>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {!rows.length && <Empty>센서가 없습니다.</Empty>}
      </div>
    </section>
  );
}
