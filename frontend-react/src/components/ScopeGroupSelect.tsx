/**
 * 범위 안 센서 그룹 선택 상자(`GET /api/admin/groups`: ADMIN은 전체, 그 밖은 소속 그룹과 하위 그룹).
 * 센서 등록 그룹, 평면도 관리 그룹 선택에 쓴다. 이름은 "상위 › 하위" 경로로 보인다.
 */
import { api } from "../api/client";
import type { Group } from "../api/types";
import { useLoad } from "./ui";

/** 그룹 ID에서 최상위까지 올라가며 "상위 › 하위" 경로 이름을 만든다(목록에 없는 상위는 생략). */
export function groupPathName(groups: Group[], id: number): string {
  const byId = new Map(groups.map((g) => [g.id, g]));
  const names: string[] = [];
  let cur = byId.get(id);
  let guard = 0;
  while (cur && guard++ < 20) {
    names.unshift(cur.name);
    cur = cur.parentId ? byId.get(cur.parentId) : undefined;
  }
  return names.join(" › ");
}

/** 범위 안 그룹 목록을 불러온다. */
export function useScopeGroups() {
  return useLoad((signal) => api.get<{ items: Group[] }>("/api/admin/groups", { signal }), []);
}

export default function ScopeGroupSelect({
  groups,
  value,
  onChange,
  noneLabel,
  disabled,
}: {
  groups: Group[];
  value: number | null;
  onChange: (id: number | null) => void;
  /** 있으면 "그룹 없음" 선택지를 이 이름으로 보인다(없으면 그룹을 꼭 골라야 한다). */
  noneLabel?: string;
  disabled?: boolean;
}) {
  const options = groups
    .map((g) => ({ id: g.id, label: groupPathName(groups, g.id) }))
    .sort((a, b) => a.label.localeCompare(b.label));
  return (
    <select value={value ?? ""} disabled={disabled} onChange={(e) => onChange(e.target.value ? Number(e.target.value) : null)}>
      {noneLabel !== undefined ? <option value="">{noneLabel}</option> : <option value="">(그룹 선택)</option>}
      {options.map((o) => (
        <option key={o.id} value={o.id}>
          {o.label}
        </option>
      ))}
    </select>
  );
}
