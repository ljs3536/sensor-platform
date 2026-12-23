/**
 * 동적 역할 생성·수정·삭제 및 메뉴·하위 탭별 접근 권한 설정 컴포넌트 (`/admin` > 역할·페이지 권한 탭).
 * - 담당 기능: 시스템 기본 역할과 사용자 정의 역할 관리, 조작 권한(`canOperate`) 토글,
 *   그룹별 메뉴·탭 권한 체크박스 매트릭스 편집, 즉시 권한 반영 저장.
 * - 주요 연동 API: `POST /api/admin/roles`, `PATCH /api/admin/roles/{code}`, `DELETE /api/admin/roles/{code}`.
 * - ADMIN이 아닌 사용자는 자기에게 있는 권한만 줄 수 있고, 기본 역할·자기 역할·자기보다 큰 역할은 볼 수만 있다(서버도 403).
 */
import { useEffect, useMemo, useState } from "react";
import { api } from "../api/client";
import type { PageCatalogItem, RoleDef } from "../api/types";
import { useAuth } from "../auth/AuthContext";
import { Empty, ErrorBox, Help, useAction } from "./ui";

/**
 * 역할 목록과 권한 편집기를 2단 분할 레이아웃으로 제공하는 컴포넌트.
 * - `roles`: 현재 등록된 전체 역할 정의 목록
 * - `catalog`: 서버에서 내려준 메뉴·하위 탭 권한 키 카탈로그
 * - `onChanged`: 생성/수정/삭제 후 상위 `AdminPage`의 역할 목록을 재조회하는 콜백
 */
export default function RoleManager({
  roles,
  catalog,
  error,
  onChanged,
}: {
  roles: RoleDef[];
  catalog: PageCatalogItem[];
  error: unknown;
  onChanged: () => void;
}) {
  // 현재 선택된 역할 코드, 신규 생성 모드 여부, 우측 편집 폼 상태
  const [selected, setSelected] = useState<string>("VIEWER");
  const [creating, setCreating] = useState(false);
  const [form, setForm] = useState({
    code: "",
    name: "",
    description: "",
    canOperate: false,
    allowedPages: new Set<string>(["site"]),
  });
  const { busy, run } = useAction();
  const { me, isAdmin, canOperate, hasPage } = useAuth();

  const current = roles.find((r) => r.code === selected) || null;

  // 자기에게 있는 권한만 줄 수 있다(ADMIN은 전부).
  const grantable = (key: string) => isAdmin || hasPage(key);
  const canGrantOperate = isAdmin || canOperate;
  // 기본 역할·자기 역할·자기보다 큰 역할은 ADMIN만 고친다.
  const readOnly =
    !isAdmin &&
    !creating &&
    !!current &&
    (current.isSystem ||
      current.code === me?.role ||
      current.isAdmin ||
      !current.allowedPages.every((k) => hasPage(k)) ||
      (current.canOperate && !canOperate));

  // 선택된 역할이 목록에서 사라지면 첫 번째 역할을 기본 선택한다.
  useEffect(() => {
    if (!creating && !current && roles.length) {
      setSelected(roles[0].code);
    }
  }, [creating, current, roles]);

  // 기존 역할 선택 시 해당 역할의 이름·설명·조작 여부·허용 페이지를 편집 폼에 반영한다.
  useEffect(() => {
    if (creating || !current) return;
    setForm({
      code: current.code,
      name: current.name,
      description: current.description || "",
      canOperate: current.canOperate,
      allowedPages: new Set(current.allowedPages || []),
    });
  }, [creating, current]);

  // 페이지 카탈로그를 메뉴 그룹(`group`)별로 묶어 매트릭스 카드로 표시할 구조를 생성한다.
  const groups = useMemo(() => {
    const map = new Map<string, { group: string; label: string; items: PageCatalogItem[] }>();
    for (const item of catalog) {
      const existing = map.get(item.group);
      if (existing) existing.items.push(item);
      else map.set(item.group, { group: item.group, label: item.groupLabel, items: [item] });
    }
    return [...map.values()];
  }, [catalog]);

  // 최고 관리자(ADMIN) 역할은 전체 권한이 고정되어 있어 이름·설명만 수정 가능하다.
  const isLockedAdmin = !creating && !!current?.isAdmin;

  // 개별 페이지/탭 권한 키 체크 토글
  const toggleKey = (key: string) => {
    if (isLockedAdmin || readOnly || !grantable(key)) return;
    setForm((f) => {
      const next = new Set(f.allowedPages);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return { ...f, allowedPages: next };
    });
  };

  // 특정 메뉴 그룹 내 편집 가능한(adminOnly 제외) 모든 탭 권한을 일괄 선택/해제한다.
  const toggleGroup = (items: PageCatalogItem[]) => {
    if (isLockedAdmin || readOnly) return;
    const editable = items.filter((i) => !i.adminOnly && grantable(i.key));
    if (!editable.length) return;
    setForm((f) => {
      const allOn = editable.every((i) => f.allowedPages.has(i.key));
      const next = new Set(f.allowedPages);
      for (const i of editable) {
        if (allOn) next.delete(i.key);
        else next.add(i.key);
      }
      return { ...f, allowedPages: next };
    });
  };

  // 신규 사용자 정의 역할 생성 폼 초기화(최소 기본 페이지: 센서 현황)
  const startCreate = () => {
    setCreating(true);
    setForm({
      code: "",
      name: "",
      description: "",
      canOperate: false,
      allowedPages: new Set(["site"]),
    });
  };

  // 생성 모드면 POST로 새 역할을 만들고, 편집 모드면 PATCH로 역할 권한을 저장한다.
  const save = () =>
    run(
      async () => {
        const pages = [...form.allowedPages];
        if (creating) {
          const code = form.code.trim().toUpperCase();
          await api.post("/api/admin/roles", {
            code,
            name: form.name.trim(),
            description: form.description.trim(),
            canOperate: form.canOperate,
            allowedPages: pages,
          });
          setCreating(false);
          setSelected(code);
        } else if (current) {
          await api.patch(`/api/admin/roles/${encodeURIComponent(current.code)}`, {
            name: form.name.trim(),
            description: form.description.trim(),
            canOperate: form.canOperate,
            allowedPages: pages,
          });
        }
        onChanged();
      },
      creating ? "새 역할을 생성했습니다." : "역할 권한을 저장했습니다. 해당 역할 사용자에게 즉시 적용됩니다.",
    );

  // 시스템 기본 역할이 아니고 소속 사용자가 없는 사용자 정의 역할을 삭제한다.
  const remove = () => {
    if (!current || current.isSystem) return;
    if (!window.confirm(`역할 '${current.name} (${current.code})'을 삭제할까요?`)) return;
    void run(() => api.del(`/api/admin/roles/${encodeURIComponent(current.code)}`), "역할을 삭제했습니다.").then((r) => {
      if (r !== undefined) {
        setSelected("VIEWER");
        onChanged();
      }
    });
  };

  const nonAdminKeys = catalog.filter((c) => !c.adminOnly && grantable(c.key)).map((c) => c.key);

  return (
    <div className="page">
      <ErrorBox error={error} onRetry={onChanged} />
      <div className="split">
        {/* 좌측 역할 목록 */}
        <section className="card">
          <header className="card-head">
            <h2>역할 목록</h2>
            <span className="card-actions">
              <button type="button" className="small" onClick={startCreate}>
                + 새 역할
              </button>
            </span>
          </header>
          <div className="page" style={{ gap: 6 }}>
            {roles.map((r) => {
              const active = !creating && selected === r.code;
              return (
                <div
                  key={r.code}
                  className={`profile-item${active ? " active" : ""}`}
                  style={{ cursor: "pointer", background: active ? "var(--row-sel)" : "var(--input-bg)" }}
                  onClick={() => {
                    setCreating(false);
                    setSelected(r.code);
                  }}
                >
                  <div className="row center" style={{ justifyContent: "space-between", gap: 6 }}>
                    <div>
                      <b>{r.name}</b> <span className="mono muted small">({r.code})</span>
                    </div>
                    <span className="chip">{r.isSystem ? "기본" : "사용자 정의"}</span>
                  </div>
                  <div className="muted small">
                    사용자 {r.userCount ?? 0}명 · 허용 페이지/탭 {r.allowedPages.length}개 ·{" "}
                    {r.isAdmin ? "전체 관리" : r.canOperate ? "조작 가능" : "조회 전용"}
                  </div>
                </div>
              );
            })}
            {!roles.length && <Empty>역할 정보를 불러오는 중…</Empty>}
          </div>
        </section>

        {/* 우측 역할 편집기 */}
        <section className="card">
          <header className="card-head">
            <h2>{creating ? "새 역할 생성" : current ? `역할 설정 · ${current.name} (${current.code})` : "역할 선택"}</h2>
            {!creating && current && !current.isSystem && !readOnly && (
              <span className="card-actions">
                <button type="button" className="danger small" disabled={busy || (current.userCount ?? 0) > 0} onClick={remove}>
                  역할 삭제
                </button>
              </span>
            )}
          </header>

          {!creating && !current ? (
            <Empty>왼쪽에서 역할을 선택하거나 ‘+ 새 역할’을 눌러 만드세요.</Empty>
          ) : (
            <div className="page">
              <div className="form-grid">
                {creating && (
                  <label className="field">
                    <span>역할 코드 (영문 대문자·숫자·_)</span>
                    <input
                      autoFocus
                      maxLength={32}
                      placeholder="예: FIELD_CHECKER"
                      value={form.code}
                      onChange={(e) => setForm({ ...form, code: e.target.value.toUpperCase() })}
                    />
                  </label>
                )}
                <label className="field">
                  <span>역할 표시명</span>
                  <input maxLength={64} placeholder="예: 현장 점검자" value={form.name} onChange={(e) => setForm({ ...form, name: e.target.value })} />
                </label>
                <label className="field" style={{ gridColumn: creating ? "1 / -1" : "span 2" }}>
                  <span>설명</span>
                  <input maxLength={300} placeholder="이 역할의 업무 범위 설명" value={form.description} onChange={(e) => setForm({ ...form, description: e.target.value })} />
                </label>
              </div>

              <div className="row center" style={{ justifyContent: "space-between", padding: "6px 10px", background: "var(--chip)", borderRadius: 8 }}>
                <label className="check">
                  <input
                    type="checkbox"
                    checked={isLockedAdmin ? true : form.canOperate}
                    disabled={isLockedAdmin || readOnly || (!canGrantOperate && !form.canOperate)}
                    onChange={(e) => setForm({ ...form, canOperate: e.target.checked })}
                  />
                  <span>
                    <b>조작 기능 허용</b>
                    <Help>센서 명령 전송 · AI 학습/추론/삭제 · 알림 확인 · 기준 초기화 · 센서 등록/정보 수정/평가 구간(장치 관리). 대상은 소속 그룹 센서입니다.</Help>
                  </span>
                </label>
                {!isLockedAdmin && !readOnly && (
                  <div className="row" style={{ gap: 6 }}>
                    <button
                      type="button"
                      className="ghost small"
                      onClick={() => setForm((f) => ({ ...f, allowedPages: new Set(nonAdminKeys) }))}
                    >
                      전체 선택
                    </button>
                    <button
                      type="button"
                      className="ghost small"
                      onClick={() => setForm((f) => ({ ...f, allowedPages: new Set(["site"]) }))}
                    >
                      최소(현황만)
                    </button>
                  </div>
                )}
              </div>

              {isLockedAdmin && (
                <div className="note">ADMIN은 항상 전체 권한입니다. 이름·설명만 바꿀 수 있습니다.</div>
              )}
              {readOnly && !isLockedAdmin && (
                <div className="note">기본 역할, 자신의 역할, 자신보다 권한이 큰 역할은 볼 수만 있습니다.</div>
              )}

              {/* 메뉴·하위 탭 매트릭스 */}
              <div className="grid two">
                {groups.map((g) => {
                  const editable = g.items.filter((i) => !i.adminOnly && grantable(i.key));
                  const allChecked = editable.length > 0 && editable.every((i) => form.allowedPages.has(i.key));
                  return (
                    <div key={g.group} className="card" style={{ background: "var(--input-bg)" }}>
                      <div className="row center" style={{ justifyContent: "space-between", marginBottom: 8, paddingBottom: 6, borderBottom: "1px solid var(--card-border)" }}>
                        <strong style={{ fontSize: 13 }}>
                          {g.label}
                          {g.group === "admin" && (
                            <Help>
                              ADMIN이 아닌 사용자는 자기 소속 그룹(하위 그룹 포함) 안의 사용자·그룹·센서만 다룹니다. 자기보다 큰 역할은 줄 수 없습니다.
                              데이터 관리(보관 기간·CSV 가져오기)는 전체에 적용됩니다.
                            </Help>
                          )}
                        </strong>
                        {!isLockedAdmin && !readOnly && editable.length > 1 && (
                          <label className="check small">
                            <input type="checkbox" checked={allChecked} onChange={() => toggleGroup(g.items)} />
                            <span>전체</span>
                          </label>
                        )}
                      </div>
                      <div className="page" style={{ gap: 6 }}>
                        {g.items.map((item) => {
                          const disabled = isLockedAdmin || readOnly || item.adminOnly || !grantable(item.key);
                          const checked = isLockedAdmin ? true : form.allowedPages.has(item.key);
                          return (
                            <label
                              key={item.key}
                              className="check"
                              style={{ opacity: disabled && !isLockedAdmin && !readOnly ? 0.55 : 1 }}
                            >
                              <input type="checkbox" checked={checked} disabled={disabled} onChange={() => toggleKey(item.key)} />
                              <span>{item.label}</span>
                            </label>
                          );
                        })}
                      </div>
                    </div>
                  );
                })}
              </div>

              <div className="row" style={{ justifyContent: "flex-end" }}>
                {creating && (
                  <button type="button" className="ghost" onClick={() => setCreating(false)}>
                    취소
                  </button>
                )}
                <button
                  type="button"
                  className="go"
                  disabled={busy || readOnly || !form.name.trim() || (creating && !form.code.trim())}
                  onClick={() => void save()}
                >
                  {creating ? "역할 생성" : "권한 저장"}
                </button>
              </div>
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
