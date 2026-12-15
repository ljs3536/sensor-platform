import { useState, type FormEvent } from "react";
import { Navigate, useNavigate, useSearchParams } from "react-router-dom";
import { ApiError, errorText } from "../api/client";
import { useAuth } from "../auth/AuthContext";
import { ThemeSwitch } from "../components/Layout";

export default function LoginPage() {
  const { me, login } = useAuth();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const next = params.get("next");
  const target = next && next.startsWith("/") && !next.startsWith("//") ? next : "/site";

  if (me) return <Navigate to={target} replace />;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setError("");
    setBusy(true);
    try {
      await login(username.trim(), password);
      navigate(target, { replace: true });
    } catch (err) {
      setError(err instanceof ApiError && err.status === 0 ? "서버에 연결할 수 없습니다." : errorText(err));
      setPassword("");
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="login-page">
      <div className="login-theme">
        <ThemeSwitch />
      </div>
      <form className="login-card" onSubmit={submit}>
        <div className="login-brand">
          <span className="brand-mark" aria-hidden="true" />
          <h1>통합 센서 플랫폼</h1>
        </div>
        <p className="muted">진동·초음파 센서 현황, 분석, 진단모델 통합 관리</p>
        <label className="field">
          <span>아이디</span>
          <input
            autoFocus
            autoComplete="username"
            value={username}
            onChange={(e) => setUsername(e.target.value)}
            required
          />
        </label>
        <label className="field">
          <span>비밀번호</span>
          <input
            type="password"
            autoComplete="current-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
            required
          />
        </label>
        {error && <div className="error-box">{error}</div>}
        <button type="submit" className="primary wide" disabled={busy || !username || !password}>
          {busy ? "로그인 중…" : "로그인"}
        </button>
        <p className="muted small">5회 연속 실패하면 계정이 15분간 잠깁니다.</p>
      </form>
    </div>
  );
}
