/**
 * 관리자 페이지 (`/admin`): 사용자·센서 그룹·동적 역할·감사 로그·데이터 관리·평면도 배치. 탭은 URL(`?tab=`)에 둔다.
 * - 탭마다 역할 권한 키(`admin.users` 등)가 있고, 권한이 있는 탭만 보인다. ADMIN은 전부.
 * - ADMIN이 아니면 서버가 소속 그룹(하위 그룹 포함) 범위의 사용자·그룹만 돌려주고, 범위 밖 변경은 403으로 막는다.
 * - 담당 기능:
 *   1) 사용자 탭: 계정 생성, 이름·역할·활성·소속 그룹 수정, 잠금 해제, 비밀번호 초기화(권한 변경 시 기존 세션 즉시 무효화)
 *   2) 센서 그룹 탭: 계층형 트리 그룹 생성·수정·삭제 및 소속 센서 MAC 일괄 배정(미배정 신규 MAC 포함)
 *   3) 역할·페이지 권한 탭: `RoleManager`를 통한 동적 역할 생성·권한 매트릭스 편집
 *   4) 감사 로그 탭: 작업·MAC·기간 필터 기반 페이징 조회 및 상세 JSON 모달
 *   5) 데이터 관리 탭: `DataManagement`(원본 보관 기간 · CSV 가져오기)
 *   6) 평면도 배치 탭: `PlanEditor`(도면 추가·이미지 교체·이름 수정·삭제·센서 배치)
 * - 주요 연동 API: `/api/admin/users`, `/api/admin/groups`, `/api/admin/roles`, `/api/admin/audit-logs`, `/api/devices`.
 * - 주요 하위 컴포넌트: `RoleManager`, `PlanEditor`, `UsersTab`, `UserModal`, `GroupsTab`, `GroupModal`, `GroupDevices`, `AuditTab`.
 */
import { useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api, qs } from "../api/client";
import type { AdminUser, AuditLog, Device, Group, Page, PageCatalogItem, Role, RoleDef } from "../api/types";
import { ADMIN_PAGES, useAuth } from "../auth/AuthContext";
import DataManagement from "../components/DataManagement";
import PlanEditor from "../components/PlanEditor";
import RoleManager from "../components/RoleManager";
import { Empty, ErrorBox, Help, Modal, Pager, useAction, useLoad } from "../components/ui";
import { fmtTime, ROLE_LABEL } from "../lib/format";

const TABS = [
  { id: "users", label: "사용자", page: "admin.users" },
  { id: "groups", label: "센서 그룹", page: "admin.groups" },
  { id: "roles", label: "역할 · 페이지 권한", page: "admin.roles" },
  { id: "audit", label: "감사 로그", page: "admin.audit" },
  { id: "data", label: "데이터 관리", page: "admin.data" },
  { id: "plan", label: "평면도 배치", page: "admin.plan" },
] as const;

/** 역할을 이 사용자가 줄 수 있는지(ADMIN 역할이 아니고, 허용 페이지·조작 허용이 자기 범위 안). ADMIN은 전부. */
function useGrantableRole() {
  const { isAdmin, canOperate, hasPage } = useAuth();
  return (r: RoleDef) => isAdmin || (!r.isAdmin && r.allowedPages.every((k) => hasPage(k)) && (!r.canOperate || canOperate));
}

/**
 * 6개 관리 탭(사용자 · 센서 그룹 · 역할/페이지 권한 · 감사 로그 · 데이터 관리 · 평면도 배치)을 전환하는 최상위 관리 페이지 컴포넌트.
 * 그룹 목록과 역할 목록은 상위에서 공유 로드해 탭 간 데이터 일관성을 유지한다.
 */
export default function AdminPage() {
  const [params, setParams] = useSearchParams();
  const { hasPage } = useAuth();
  const tabs = TABS.filter((x) => hasPage(x.page));
  const tab = tabs.find((x) => x.id === params.get("tab"))?.id ?? tabs[0]?.id;
  // 그룹·역할 목록은 사용자 탭의 선택지로도 쓴다. 권한이 없으면 부르지 않는다(403 방지).
  const needGroups = hasPage("admin.users", "admin.groups");
  const needRoles = hasPage("admin.users", "admin.roles");
  const groups = useLoad(
    (signal) => (needGroups ? api.get<{ items: Group[] }>("/api/admin/groups", { signal }) : Promise.resolve({ items: [] as Group[] })),
    [needGroups],
  );
  const roles = useLoad(
    (signal) =>
      needRoles
        ? api.get<{ items: RoleDef[]; catalog: PageCatalogItem[] }>("/api/admin/roles", { signal })
        : Promise.resolve({ items: [] as RoleDef[], catalog: [] as PageCatalogItem[] }),
    [needRoles],
  );
  const roleList = roles.data?.items || [];
  if (!hasPage(...ADMIN_PAGES) || !tab) return <section className="card"><Empty>관리자 메뉴 권한이 없습니다.</Empty></section>;
  return (
    <div className="page">
      <div className="underline-tabbar">
        <div className="underline-tabs">
          {tabs.map((x) => (
            <button key={x.id} type="button" className={tab === x.id ? "active" : ""} onClick={() => setParams({ tab: x.id })}>
              {x.label}
            </button>
          ))}
        </div>
      </div>
      {tab === "users" && <UsersTab groups={groups.data?.items || []} roles={roleList} />}
      {tab === "groups" && <GroupsTab groups={groups.data?.items || []} onChanged={groups.reload} error={groups.error} />}
      {tab === "roles" && (
        <RoleManager
          roles={roleList}
          catalog={roles.data?.catalog || []}
          error={roles.error}
          onChanged={roles.reload}
        />
      )}
      {tab === "audit" && <AuditTab />}
      {tab === "data" && <DataManagement />}
      {tab === "plan" && <PlanEditor />}
    </div>
  );
}

// ---------------------------------------------------------------- 그룹 트리 도우미
/** 특정 그룹 ID로부터 최상위 부모까지 역추적해 `"상위 › 중위 › 하위"` 형태의 계층 경로 문자열을 생성한다. */
function groupPath(groups: Group[], id: number): string {
  const byId = new Map(groups.map((g) => [g.id, g]));
  const names: string[] = [];
  let cur = byId.get(id);
  let guard = 0;
  while (cur && guard < 20) {
    names.unshift(cur.name);
    cur = cur.parentId ? byId.get(cur.parentId) : undefined;
    guard += 1;
  }
  return names.join(" › ");
}

/** 평면 그룹 배열을 부모-자식 깊이 우선(DFS) 순서와 들여쓰기 깊이(`depth`) 목록으로 정렬한다. */
function orderedTree(groups: Group[]): { group: Group; depth: number }[] {
  const children = new Map<number | null, Group[]>();
  groups.forEach((g) => {
    const key = g.parentId && groups.some((p) => p.id === g.parentId) ? g.parentId : null;
    children.set(key, [...(children.get(key) || []), g]);
  });
  const out: { group: Group; depth: number }[] = [];
  const walk = (parent: number | null, depth: number) => {
    (children.get(parent) || []).sort((a, b) => a.name.localeCompare(b.name)).forEach((g) => {
      out.push({ group: g, depth });
      walk(g.id, depth + 1);
    });
  };
  walk(null, 0);
  return out;
}

/** 계층형 들여쓰기 체크박스 트리로 사용자의 소속 그룹 다중 선택 UI를 렌더링한다. */
function GroupChecks({ groups, value, onChange }: { groups: Group[]; value: number[]; onChange: (ids: number[]) => void }) {
  return (
    <div className="group-tree" style={{ maxHeight: 200, overflow: "auto", border: "1px solid var(--card-border)", borderRadius: 6, padding: 4 }}>
      {orderedTree(groups).map(({ group, depth }) => (
        <label key={group.id} className="check" style={{ paddingLeft: depth * 16 + 4 }}>
          <input
            type="checkbox"
            checked={value.includes(group.id)}
            onChange={(e) => onChange(e.target.checked ? [...value, group.id] : value.filter((v) => v !== group.id))}
          />
          {group.name} <span className="muted small">센서 {group.deviceCount}</span>
        </label>
      ))}
      {!groups.length && <span className="muted small">그룹이 없습니다. 센서 그룹 탭에서 만드세요.</span>}
    </div>
  );
}

// ---------------------------------------------------------------- 사용자
/** 사용자 계정 목록 표와 생성/편집 모달을 관리하는 탭 컴포넌트. */
function UsersTab({ groups, roles }: { groups: Group[]; roles: RoleDef[] }) {
  const { me, isAdmin } = useAuth();
  const users = useLoad((signal) => api.get<{ items: AdminUser[] }>("/api/admin/users", { signal }), []);
  const [edit, setEdit] = useState<AdminUser | "new" | null>(null);
  const roleNameMap = useMemo(() => new Map(roles.map((r) => [r.code, r.name])), [roles]);
  return (
    <section className="card">
      <header className="card-head">
        <h2>사용자</h2>
        <span className="muted small">
          ADMIN은 전체 센서, 그 밖의 역할은 소속 그룹(하위 그룹 포함)의 센서만 봅니다.
          {!isAdmin && (
            <Help>관리할 수 있는 사용자만 보입니다: 소속 그룹이 모두 내 소속 그룹(하위 그룹 포함) 안에 있고, 역할이 내 권한 범위 안인 사용자.</Help>
          )}
        </span>
        <span className="card-actions">
          <button type="button" onClick={() => setEdit("new")}>
            사용자 추가
          </button>
        </span>
      </header>
      <ErrorBox error={users.error} onRetry={users.reload} />
      <div className="table-wrap">
        <table className="data">
          <thead>
            <tr>
              <th>아이디</th>
              <th>이름</th>
              <th>역할</th>
              <th>소속 그룹</th>
              <th>상태</th>
              <th>마지막 로그인</th>
              <th>생성</th>
            </tr>
          </thead>
          <tbody>
            {(users.data?.items || []).map((u) => (
              <tr key={u.id} className="click" onClick={() => setEdit(u)}>
                <td>
                  <b>{u.username}</b>
                  {u.id === me?.id && <span className="muted small"> (나)</span>}
                </td>
                <td>{u.displayName}</td>
                <td>
                  <span className={`role role-${u.role}`}>{roleNameMap.get(u.role) || ROLE_LABEL[u.role] || u.role}</span>
                </td>
                <td>{u.role === "ADMIN" ? <span className="muted">전체</span> : u.groups.map((g) => g.name).join(", ") || <span className="error-text">없음</span>}</td>
                <td>
                  {!u.enabled ? (
                    <span className="chip off">비활성</span>
                  ) : u.locked ? (
                    <span className="chip off">잠김 ~{fmtTime(u.lockedUntil).slice(11)}</span>
                  ) : (
                    <span className="chip on">사용</span>
                  )}
                  {u.failedLoginCount > 0 && <span className="muted small"> 실패 {u.failedLoginCount}</span>}
                </td>
                <td>{fmtTime(u.lastLoginAt)}</td>
                <td>{fmtTime(u.createdAt, false)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {edit && <UserModal user={edit === "new" ? null : edit} groups={groups} roles={roles} onClose={() => setEdit(null)} onSaved={users.reload} />}
    </section>
  );
}

/** 사용자 신규 생성 및 기존 계정 정보·소속 그룹·잠금 해제·비밀번호 초기화 모달 컴포넌트. */
function UserModal({ user, groups, roles, onClose, onSaved }: { user: AdminUser | null; groups: Group[]; roles: RoleDef[]; onClose: () => void; onSaved: () => void }) {
  const [form, setForm] = useState({
    username: user?.username || "",
    password: "",
    displayName: user?.displayName || "",
    role: (user?.role || "VIEWER") as Role,
    enabled: user?.enabled ?? true,
    groupIds: user?.groups.map((g) => g.id) || [],
  });
  const [newPassword, setNewPassword] = useState("");
  const { busy, run } = useAction();
  const { me, isAdmin } = useAuth();
  const grantable = useGrantableRole();
  // ADMIN이 아니면 자기 자신은 표시 이름만 바꾼다(역할·그룹·사용 여부·비밀번호 초기화는 다른 관리자가).
  const selfLimited = !isAdmin && !!user && user.id === me?.id;
  const roleOptions = roles.filter((r) => grantable(r) || r.code === form.role);

  const save = () =>
    run(
      async () => {
        if (!user) {
          await api.post("/api/admin/users", {
            username: form.username.trim(),
            password: form.password,
            displayName: form.displayName.trim(),
            role: form.role,
            groupIds: form.groupIds,
          });
        } else {
          const res = await api.patch<{ sessionsInvalidated: number }>(`/api/admin/users/${user.id}`, {
            displayName: form.displayName.trim(),
            role: form.role,
            enabled: form.enabled,
            groupIds: form.groupIds,
          });
          if (res.sessionsInvalidated) window.setTimeout(() => window.alert(`기존 로그인 세션 ${res.sessionsInvalidated}개를 종료했습니다.`), 0);
        }
        onSaved();
        onClose();
      },
      user ? "사용자를 저장했습니다." : "사용자를 추가했습니다.",
    );

  return (
    <Modal
      title={user ? `사용자 · ${user.username}` : "사용자 추가"}
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            닫기
          </button>
          <button type="button" disabled={busy || (!user && (!form.username.trim() || form.password.length < 8))} onClick={() => void save()}>
            저장
          </button>
        </>
      }
    >
      {!user && (
        <div className="form-grid">
          <label className="field">
            <span>아이디 (영문·숫자·._-)</span>
            <input autoFocus value={form.username} maxLength={50} onChange={(e) => setForm({ ...form, username: e.target.value })} />
          </label>
          <label className="field">
            <span>비밀번호 (8자 이상)</span>
            <input type="password" autoComplete="new-password" value={form.password} onChange={(e) => setForm({ ...form, password: e.target.value })} />
          </label>
        </div>
      )}
      <div className="form-grid">
        <label className="field">
          <span>표시 이름</span>
          <input maxLength={100} value={form.displayName} onChange={(e) => setForm({ ...form, displayName: e.target.value })} />
        </label>
        <label className="field">
          <span>역할</span>
          <select value={form.role} disabled={selfLimited} onChange={(e) => setForm({ ...form, role: e.target.value as Role })}>
            {roleOptions.length ? (
              roleOptions.map((r) => (
                <option key={r.code} value={r.code}>
                  {r.name} ({r.code})
                </option>
              ))
            ) : (
              <>
                <option value="ADMIN">관리자 (ADMIN)</option>
                <option value="OPERATOR">운영자 (OPERATOR)</option>
                <option value="VIEWER">뷰어 (VIEWER)</option>
              </>
            )}
          </select>
        </label>
        {user && (
          <label className="check">
            <input type="checkbox" checked={form.enabled} disabled={selfLimited} onChange={(e) => setForm({ ...form, enabled: e.target.checked })} />
            사용(로그인 허용)
          </label>
        )}
      </div>
      <div className="field">
        <span>소속 그룹 {form.role === "ADMIN" && "(ADMIN은 그룹과 상관없이 전체)"}</span>
        {selfLimited ? (
          <span className="muted small">{user?.groups.map((g) => g.name).join(", ") || "없음"} (자신의 소속 그룹은 바꿀 수 없습니다)</span>
        ) : (
          <GroupChecks groups={groups} value={form.groupIds} onChange={(ids) => setForm({ ...form, groupIds: ids })} />
        )}
      </div>
      {user && !selfLimited && (
        <section className="card">
          <header className="card-head">
            <h2>계정 조치</h2>
          </header>
          <div className="row">
            {user.locked && (
              <button
                type="button"
                className="ghost"
                disabled={busy}
                onClick={() => void run(() => api.patch(`/api/admin/users/${user.id}`, { unlock: true }), "잠금을 풀었습니다.").then(() => (onSaved(), onClose()))}
              >
                잠금 해제
              </button>
            )}
            <label className="field grow">
              <span>새 비밀번호(초기화, 8자 이상)</span>
              <input type="password" autoComplete="new-password" value={newPassword} onChange={(e) => setNewPassword(e.target.value)} />
            </label>
            <button
              type="button"
              className="danger"
              disabled={busy || newPassword.length < 8}
              onClick={() =>
                void run(
                  () => api.post(`/api/admin/users/${user.id}/reset-password`, { newPassword }),
                  "비밀번호를 초기화했습니다. 기존 세션은 종료됩니다.",
                ).then(() => setNewPassword(""))
              }
            >
              비밀번호 초기화
            </button>
          </div>
          <p className="hint">
            역할 변경·사용 끄기는 즉시 로그아웃됩니다.
            <Help>그 사용자의 기존 로그인이 바로 끊깁니다. 마지막 활성 ADMIN은 강등·비활성화할 수 없습니다.</Help>
          </p>
        </section>
      )}
    </Modal>
  );
}

// ---------------------------------------------------------------- 그룹
/** 좌측 계층형 그룹 트리와 우측 선택 그룹 소속 센서 배정 패널을 구성하는 탭 컴포넌트. */
function GroupsTab({ groups, onChanged, error }: { groups: Group[]; onChanged: () => void; error: unknown }) {
  const { me, isAdmin } = useAuth();
  // ADMIN이 아니면 자기 소속 그룹 자체는 이름·위치 변경·삭제를 못 하고, 그 아래에만 그룹을 만든다.
  const ownIds = useMemo(() => new Set((isAdmin ? [] : me?.groups || []).map((g) => g.id)), [isAdmin, me]);
  const [sel, setSel] = useState<number | null>(null);
  const [edit, setEdit] = useState<Group | "new" | null>(null);
  const group = groups.find((g) => g.id === sel) || null;
  useEffect(() => {
    if (sel && !groups.some((g) => g.id === sel)) setSel(null);
  }, [groups, sel]);

  return (
    <div className="split">
      <section className="card">
        <header className="card-head">
          <h2>그룹 계층</h2>
          <span className="card-actions">
            <button type="button" className="small" disabled={!isAdmin && !sel} title={!isAdmin && !sel ? "상위 그룹을 먼저 고르세요" : undefined} onClick={() => setEdit("new")}>
              그룹 추가
            </button>
          </span>
        </header>
        <ErrorBox error={error} onRetry={onChanged} />
        <div className="group-tree">
          {orderedTree(groups).map(({ group: g, depth }) => (
            <div key={g.id} className={`group-node${sel === g.id ? " sel" : ""}`} style={{ paddingLeft: depth * 16 + 6 }} onClick={() => setSel(g.id)}>
              <span className="grow">{g.name}</span>
              <span className="muted small">
                센서 {g.deviceCount} · 사용자 {g.userCount}
              </span>
            </div>
          ))}
          {!groups.length && <Empty>그룹이 없습니다.</Empty>}
        </div>
      </section>
      {group ? (
        <GroupDevices key={group.id} group={group} groups={groups} onEdit={ownIds.has(group.id) ? undefined : () => setEdit(group)} onChanged={onChanged} />
      ) : (
        <section className="card">
          <Empty>왼쪽에서 그룹을 고르면 소속 센서를 배정할 수 있습니다.</Empty>
        </section>
      )}
      {edit && (
        <GroupModal
          group={edit === "new" ? null : edit}
          groups={groups}
          defaultParent={edit === "new" ? sel : null}
          allowTop={isAdmin}
          onClose={() => setEdit(null)}
          onSaved={(id) => {
            onChanged();
            if (id) setSel(id);
          }}
        />
      )}
    </div>
  );
}

/** 그룹 생성·수정·삭제 모달 컴포넌트(자기 자신 및 하위 그룹을 상위로 선택할 수 없도록 순환 참조 차단). */
function GroupModal({
  group,
  groups,
  defaultParent,
  allowTop,
  onClose,
  onSaved,
}: {
  group: Group | null;
  groups: Group[];
  defaultParent: number | null;
  allowTop: boolean;
  onClose: () => void;
  onSaved: (id?: number) => void;
}) {
  const [name, setName] = useState(group?.name || "");
  const [description, setDescription] = useState(group?.description || "");
  const [parentId, setParentId] = useState<number | "">(group ? group.parentId ?? "" : defaultParent ?? "");
  const { busy, run } = useAction();

  // 자기 자신·하위 그룹은 상위로 고를 수 없다(순환 방지, 서버도 400).
  const blocked = useMemo(() => {
    if (!group) return new Set<number>();
    const out = new Set<number>([group.id]);
    let grew = true;
    while (grew) {
      grew = false;
      groups.forEach((g) => {
        if (g.parentId && out.has(g.parentId) && !out.has(g.id)) {
          out.add(g.id);
          grew = true;
        }
      });
    }
    return out;
  }, [group, groups]);

  const save = () =>
    run(async () => {
      const body = { name: name.trim(), description: description.trim(), parentId: parentId === "" ? null : parentId };
      if (group) {
        await api.patch(`/api/admin/groups/${group.id}`, body);
        onSaved(group.id);
      } else {
        const res = await api.post<{ id: number }>("/api/admin/groups", body);
        onSaved(res.id);
      }
      onClose();
    }, "그룹을 저장했습니다.");

  return (
    <Modal
      title={group ? `그룹 · ${group.name}` : "그룹 추가"}
      onClose={onClose}
      footer={
        <>
          {group && (
            <button
              type="button"
              className="danger"
              style={{ marginRight: "auto" }}
              disabled={busy}
              onClick={() => {
                if (!window.confirm(`그룹 '${group.name}'을(를) 삭제할까요? 센서·패킷은 그대로 두고 배정만 풉니다.`)) return;
                void run(() => api.del(`/api/admin/groups/${group.id}`), "그룹을 삭제했습니다.").then((r) => r !== undefined && (onSaved(), onClose()));
              }}
            >
              삭제
            </button>
          )}
          <button type="button" className="ghost" onClick={onClose}>
            닫기
          </button>
          <button type="button" disabled={busy || !name.trim()} onClick={() => void save()}>
            저장
          </button>
        </>
      }
    >
      <label className="field">
        <span>이름 (1~100자)</span>
        <input autoFocus maxLength={100} value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <label className="field">
        <span>상위 그룹</span>
        <select value={parentId} onChange={(e) => setParentId(e.target.value ? Number(e.target.value) : "")}>
          {allowTop && <option value="">(최상위)</option>}
          {groups
            .filter((g) => !blocked.has(g.id))
            .map((g) => (
              <option key={g.id} value={g.id}>
                {groupPath(groups, g.id)}
              </option>
            ))}
        </select>
      </label>
      <label className="field">
        <span>설명 (300자)</span>
        <textarea rows={2} maxLength={300} value={description} onChange={(e) => setDescription(e.target.value)} />
      </label>
    </Modal>
  );
}

/**
 * 선택된 그룹의 소속 센서 MAC 목록을 듀얼 리스트로 편집·일괄 저장(`PUT /api/admin/groups/{id}/devices`)하는 패널.
 * 아직 패킷을 수신하지 않은 신규 센서 MAC도 수동으로 선배정할 수 있다.
 */
function GroupDevices({ group, groups, onEdit, onChanged }: { group: Group; groups: Group[]; onEdit?: () => void; onChanged: () => void }) {
  const data = useLoad(
    (signal) =>
      api.get<{ assignedMacs: string[]; unassignedMacs: string[]; parentId: number | null; candidateMacs: string[] | null }>(
        `/api/admin/groups/${group.id}/devices`,
        { signal },
      ),
    [group.id],
  );
  const devices = useLoad((signal) => api.get<{ items: Device[] }>("/api/devices", { signal }), []);
  const [assigned, setAssigned] = useState<string[]>([]);
  const [pickL, setPickL] = useState<Set<string>>(new Set());
  const [pickR, setPickR] = useState<Set<string>>(new Set());
  const [filter, setFilter] = useState("");
  const [onlyUnassigned, setOnlyUnassigned] = useState(true);
  const [manual, setManual] = useState("");
  const { busy, run } = useAction();

  useEffect(() => {
    if (data.data) setAssigned(data.data.assignedMacs);
  }, [data.data]);

  const names = new Map((devices.data?.items || []).map((d) => [d.mac, d.displayName]));
  const unassignedSet = new Set(data.data?.unassignedMacs || []);
  // 하위 그룹: 상위 그룹에 직접 배정된 센서가 후보(체크하면 미배정 센서도). 최상위 그룹: 미배정 센서 또는 전체 센서.
  const parentId = data.data?.parentId ?? null;
  const candidates = data.data?.candidateMacs ?? null;
  const parentName = parentId ? groups.find((g) => g.id === parentId)?.name || "상위 그룹" : "";
  const pool = (
    candidates
      ? [...new Set([...candidates, ...(onlyUnassigned ? [] : [...unassignedSet])])]
      : onlyUnassigned
        ? [...unassignedSet]
        : [...new Set([...(devices.data?.items || []).map((d) => d.mac), ...unassignedSet])]
  )
    .filter((m) => !assigned.includes(m))
    .filter((m) => !filter || m.includes(filter.toUpperCase()) || (names.get(m) || "").includes(filter))
    .sort();
  const dirty = data.data && JSON.stringify([...assigned].sort()) !== JSON.stringify([...data.data.assignedMacs].sort());

  const label = (m: string) => (names.get(m) ? `${names.get(m)} · ${m}` : m);

  return (
    <section className="card">
      <header className="card-head">
        <h2>{groupPath(groups, group.id)}</h2>
        <span className="muted small">{group.description}</span>
        {onEdit && (
          <span className="card-actions">
            <button type="button" className="small ghost" onClick={onEdit}>
              그룹 수정
            </button>
          </span>
        )}
      </header>
      <ErrorBox error={data.error} onRetry={data.reload} />
      <div className="dual-list">
        <div>
          <div className="row center" style={{ marginBottom: 4 }}>
            <b>소속 센서 {assigned.length}</b>
          </div>
          <div className="list">
            {assigned.map((m) => (
              <label key={m}>
                <input
                  type="checkbox"
                  checked={pickL.has(m)}
                  onChange={(e) => {
                    const next = new Set(pickL);
                    if (e.target.checked) next.add(m);
                    else next.delete(m);
                    setPickL(next);
                  }}
                />
                <span className="mono small">{label(m)}</span>
              </label>
            ))}
          </div>
        </div>
        <div className="mid">
          <button type="button" className="ghost" disabled={!pickR.size} onClick={() => (setAssigned([...assigned, ...pickR]), setPickR(new Set()))}>
            ← 추가
          </button>
          <button type="button" className="ghost" disabled={!pickL.size} onClick={() => (setAssigned(assigned.filter((m) => !pickL.has(m))), setPickL(new Set()))}>
            빼기 →
          </button>
        </div>
        <div>
          <div className="row center" style={{ marginBottom: 4 }}>
            <input className="grow" placeholder="검색" value={filter} onChange={(e) => setFilter(e.target.value)} />
            {candidates ? (
              <label className="check small">
                <input type="checkbox" checked={!onlyUnassigned} onChange={(e) => setOnlyUnassigned(!e.target.checked)} />
                미배정 센서도
              </label>
            ) : (
              <label className="check small">
                <input type="checkbox" checked={onlyUnassigned} onChange={(e) => setOnlyUnassigned(e.target.checked)} />
                미배정만
              </label>
            )}
          </div>
          {candidates && (
            <div className="muted small" style={{ marginBottom: 4 }}>
              상위 그룹 ‘{parentName}’의 센서
              <Help>
                하위 그룹에 넣은 센서는 상위 그룹의 직접 배정에서 빠집니다. 상위 그룹 사용자는 하위 그룹을 통해 계속 봅니다.
                하위 그룹에서 빼면 상위 그룹으로 돌아갑니다. 다른 그룹의 센서를 옮기려면 그 그룹에서 먼저 빼세요.
              </Help>
            </div>
          )}
          <div className="list">
            {pool.map((m) => (
              <label key={m}>
                <input
                  type="checkbox"
                  checked={pickR.has(m)}
                  onChange={(e) => {
                    const next = new Set(pickR);
                    if (e.target.checked) next.add(m);
                    else next.delete(m);
                    setPickR(next);
                  }}
                />
                <span className="mono small">
                  {label(m)}
                  {unassignedSet.has(m) && <span className="muted"> · 미배정</span>}
                </span>
              </label>
            ))}
          </div>
        </div>
      </div>
      <div className="row" style={{ marginTop: 8 }}>
        <input placeholder="MAC 직접 추가(아직 수신 전인 센서)" value={manual} onChange={(e) => setManual(e.target.value)} />
        <button
          type="button"
          className="ghost"
          disabled={!manual.trim()}
          onClick={() => {
            const m = manual.trim().toUpperCase();
            if (!assigned.includes(m)) setAssigned([...assigned, m]);
            setManual("");
          }}
        >
          추가
        </button>
        <span className="spacer grow" />
        {dirty && <span className="muted small">저장하지 않은 변경이 있습니다.</span>}
        <button
          type="button"
          disabled={busy || !dirty}
          onClick={() =>
            void run(() => api.put(`/api/admin/groups/${group.id}/devices`, { macs: assigned }), "소속 센서를 저장했습니다.").then((r) => {
              if (r !== undefined) {
                data.reload();
                onChanged();
              }
            })
          }
        >
          저장
        </button>
      </div>
    </section>
  );
}

// ---------------------------------------------------------------- 감사 로그
/** 감사 로그 필터 드롭다운에 노출되는 전체 감사 액션 코드 목록. */
const ACTIONS = [
  "LOGIN",
  "LOGIN_FAILED",
  "LOGIN_LOCKED",
  "LOGOUT",
  "PASSWORD_CHANGE",
  "USER_CREATE",
  "USER_UPDATE",
  "USER_RESET_PASSWORD",
  "GROUP_CREATE",
  "GROUP_UPDATE",
  "GROUP_DELETE",
  "GROUP_DEVICES_REPLACE",
  "SENSOR_COMMAND",
  "MONITOR_CONNECT",
  "MONITOR_DISCONNECT",
  "DEVICE_UPDATE",
  "DEVICE_NAME_DELETE",
  "DEVICE_VISIBLE",
  "DEVICE_KIND_VIEW",
  "SRSS_LIMIT_UPDATE",
  "DEVICE_ACTIVE_MODEL",
  "DEVICE_PHOTO_UPLOAD",
  "DEVICE_PHOTO_DELETE",
  "FLOOR_PLAN_CREATE",
  "FLOOR_PLAN_UPDATE",
  "FLOOR_PLAN_IMAGE_UPDATE",
  "FLOOR_PLAN_DELETE",
  "PLACEMENTS_SAVE",
  "SITE_EVENT_ACK",
  "MODEL_TRAIN",
  "MODEL_TRAIN_CANCEL",
  "MODEL_RENAME",
  "MODEL_THRESHOLD",
  "MODEL_DELETE",
  "AUTO_INFER_TOGGLE",
  "INFER_HISTORY_DELETE",
  "ULTRASONIC_DB_UPDATE",
  "MEMS_CORRECTION_UPDATE",
  "STAT_PROFILE_CREATE",
  "STATS_REBUILD",
  "ULTRA_BASELINE_UPDATE",
  "RETENTION_UPDATE",
  "CSV_IMPORT_START",
];

/** 작업 유형·대상 MAC·날짜 범위 필터로 감사 로그를 페이징 조회하고 상세 JSON을 확인하는 탭 컴포넌트. */
function AuditTab() {
  const [f, setF] = useState({ action: "", mac: "", start: "", end: "", page: 0 });
  const [applied, setApplied] = useState(f);
  const logs = useLoad(
    (signal) => api.get<Page<AuditLog>>(`/api/admin/audit-logs${qs({ ...applied, size: 50 })}`, { signal }),
    [applied.action, applied.mac, applied.start, applied.end, applied.page],
  );
  const [open, setOpen] = useState<AuditLog | null>(null);
  const pages = logs.data ? Math.max(1, Math.ceil(logs.data.total / logs.data.size)) : 1;
  return (
    <section className="card">
      <div className="row" style={{ marginBottom: 8 }}>
        <label className="field">
          <span>작업</span>
          <select value={f.action} onChange={(e) => setF({ ...f, action: e.target.value })}>
            <option value="">전체</option>
            {ACTIONS.map((a) => (
              <option key={a}>{a}</option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>MAC</span>
          <input value={f.mac} onChange={(e) => setF({ ...f, mac: e.target.value })} />
        </label>
        <label className="field">
          <span>시작</span>
          <input type="date" value={f.start} onChange={(e) => setF({ ...f, start: e.target.value })} />
        </label>
        <label className="field">
          <span>종료</span>
          <input type="date" value={f.end} onChange={(e) => setF({ ...f, end: e.target.value })} />
        </label>
        <button type="button" onClick={() => setApplied({ ...f, end: f.end ? `${f.end} 23:59:59` : "", page: 0 })}>
          조회
        </button>
        <span className="spacer grow" />
        <span className="muted small">{logs.data?.total ?? 0}건</span>
      </div>
      <ErrorBox error={logs.error} onRetry={logs.reload} />
      <div className="table-wrap" style={{ maxHeight: 620 }}>
        <table className="data">
          <thead>
            <tr>
              <th>시각</th>
              <th>사용자</th>
              <th>작업</th>
              <th>대상 MAC</th>
              <th>내용</th>
              <th>IP</th>
            </tr>
          </thead>
          <tbody>
            {(logs.data?.items || []).map((l) => {
              const macs = Array.isArray(l.detail?.macs) ? (l.detail?.macs as string[]) : null;
              return (
                <tr key={l.id} className="click" onClick={() => setOpen(l)}>
                  <td>{fmtTime(l.createdAt)}</td>
                  <td>{l.username || "-"}</td>
                  <td className="mono">{l.action}</td>
                  <td className="mono">{l.targetMac || (macs ? `${macs.length}대` : "-")}</td>
                  <td className="small" style={{ maxWidth: 420, overflow: "hidden", textOverflow: "ellipsis" }}>
                    {l.detail ? JSON.stringify(l.detail) : ""}
                  </td>
                  <td className="muted">{l.ipAddr}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
        {!logs.data?.items.length && <Empty>{logs.loading ? "불러오는 중…" : "기록이 없습니다."}</Empty>}
      </div>
      <Pager page={(applied.page || 0) + 1} pages={pages} onPage={(p) => setApplied({ ...applied, page: p - 1 })} />
      {open && (
        <Modal title={`${open.action} · ${fmtTime(open.createdAt)}`} onClose={() => setOpen(null)}>
          <dl className="kv">
            <dt>사용자</dt>
            <dd>{open.username || "-"}</dd>
            <dt>대상 MAC</dt>
            <dd>{open.targetMac || "-"}</dd>
            <dt>IP</dt>
            <dd>{open.ipAddr}</dd>
          </dl>
          <pre className="payload">{JSON.stringify(open.detail, null, 2)}</pre>
        </Modal>
      )}
    </section>
  );
}
