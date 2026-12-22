/**
 * 내 계정 화면 (`/account`). 로그인한 사용자라면 역할과 관계없이 들어올 수 있다(별도 권한 키 없음).
 * - 진입: 오른쪽 위 사용자 칩의 이름. 예전 주소 `/settings?tab=account`는 이 화면으로 이동한다.
 * - 담당 기능: 아이디·역할·소속 그룹 표시, 본인 비밀번호 변경. 추후 부서·연락처 같은 개인 정보 항목을 이곳에 추가한다.
 * - 주요 연동 API: `POST /api/auth/password`.
 */
import { useState } from "react";
import { api } from "../api/client";
import { useAuth } from "../auth/AuthContext";
import { useAction } from "../components/ui";

/** 로그인한 사용자의 계정 정보 조회 및 본인 비밀번호 변경 화면(`POST /api/auth/password`, 다른 세션 즉시 만료). */
export default function AccountPage() {
  const { me, isAdmin } = useAuth();
  const [form, setForm] = useState({ currentPassword: "", newPassword: "", confirm: "" });
  const { busy, run } = useAction();
  const mismatch = !!form.confirm && form.confirm !== form.newPassword;
  return (
    <div className="page">
    <section className="card" style={{ maxWidth: 520 }}>
      <header className="card-head">
        <h2>비밀번호 변경</h2>
      </header>
      <dl className="kv" style={{ marginBottom: 10 }}>
        <dt>아이디</dt>
        <dd>{me?.username}</dd>
        <dt>역할</dt>
        <dd>{me?.roleName || me?.role}</dd>
        <dt>소속 그룹</dt>
        <dd>{isAdmin ? "전체(관리자)" : me?.groups.map((g) => g.name).join(", ") || "없음"}</dd>
      </dl>
      <div className="page">
        <label className="field">
          <span>현재 비밀번호</span>
          <input type="password" autoComplete="current-password" value={form.currentPassword} onChange={(e) => setForm({ ...form, currentPassword: e.target.value })} />
        </label>
        <label className="field">
          <span>새 비밀번호 (8자 이상)</span>
          <input type="password" autoComplete="new-password" value={form.newPassword} onChange={(e) => setForm({ ...form, newPassword: e.target.value })} />
        </label>
        <label className="field">
          <span>새 비밀번호 확인</span>
          <input type="password" autoComplete="new-password" value={form.confirm} onChange={(e) => setForm({ ...form, confirm: e.target.value })} />
        </label>
        {mismatch && <span className="error-text">새 비밀번호가 서로 다릅니다.</span>}
        <div className="row">
          <button
            type="button"
            disabled={busy || !form.currentPassword || form.newPassword.length < 8 || form.newPassword !== form.confirm}
            onClick={() =>
              void run(
                () => api.post("/api/auth/password", { currentPassword: form.currentPassword, newPassword: form.newPassword }),
                "비밀번호를 바꿨습니다. 다른 곳의 로그인은 종료됩니다.",
              ).then((r) => r !== undefined && setForm({ currentPassword: "", newPassword: "", confirm: "" }))
            }
          >
            변경
          </button>
        </div>
      </div>
    </section>
    </div>
  );
}
