/**
 * 사용자 로그인 페이지(`/login`).
 * - 담당 기능: 아이디·비밀번호 입력 및 로그인 제출, 이미 인증된 경우 복귀 경로(`next`)로 자동 리다이렉트,
 *   오픈 리다이렉트 방지 검증, 화면 테마 전환(`ThemeSwitch`).
 * - 주요 연동 API/컨텍스트: `AuthContext`(`useAuth().login`), `Layout.tsx`(`ThemeSwitch`).
 */
import { useState, type FormEvent } from "react";
import { Navigate, useNavigate, useSearchParams } from "react-router-dom";
import { ApiError, errorText } from "../api/client";
import { useAuth } from "../auth/AuthContext";
import { ThemeSwitch } from "../components/Layout";

/**
 * 로그인 폼 화면 컴포넌트.
 * 5회 연속 실패 시 계정 15분 잠금 등 서버 인증 오류 메시지를 카드 내부에 표시한다.
 */
export default function LoginPage() {
  const { me, login } = useAuth();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  // 입력 폼 상태 및 제출 중/오류 상태
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  // 오픈 리다이렉트 방지: 내부 상대 경로(`/` 시작, `//` 제외)만 복귀 대상으로 허용한다.
  const next = params.get("next");
  const target = next && next.startsWith("/") && !next.startsWith("//") ? next : "/site";

  // 이미 로그인 세션이 유효하면 즉시 목표 화면으로 이동한다.
  if (me) return <Navigate to={target} replace />;

  // 로그인 폼 제출 핸들러: 실패 시 비밀번호 입력을 초기화하고 오류를 표시한다.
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
