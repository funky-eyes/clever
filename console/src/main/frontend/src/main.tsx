import React, { FormEvent, useCallback, useState } from 'react';
import { createRoot } from 'react-dom/client';
import './style.css';

type Gateway = {
  id: string;
  name: string;
  url: string;
  transport: string;
  enabled: boolean;
  visibility: 'public' | 'private' | 'team';
  team_id: string | null;
  version: number;
  tool_count: number;
  prompt_count: number;
  resource_count: number;
};

type LoginResponse = { access_token: string; token_type: string; token_use: 'session'; expires_in: number };

function App() {
  const [token, setToken] = useState('');
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [gateways, setGateways] = useState<Gateway[]>([]);
  const [name, setName] = useState('');
  const [url, setUrl] = useState('');
  const [visibility, setVisibility] = useState<Gateway['visibility']>('public');
  const [teamId, setTeamId] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('Use an interactive session or paste an existing bearer credential. Credentials stay in page memory only.');

  const api = useCallback(async (path: string, init: RequestInit = {}) => {
    if (!token) throw new Error('Authenticate or enter a bearer credential first.');
    const response = await fetch(path, {
      ...init,
      headers: {
        'content-type': 'application/json',
        authorization: `Bearer ${token}`,
        ...(init.headers ?? {})
      }
    });
    if (response.status === 204) return null;
    const text = await response.text();
    let body: unknown = null;
    try { body = text ? JSON.parse(text) : null; } catch { body = text; }
    if (!response.ok) {
      const detail = typeof body === 'object' && body && 'detail' in body
        ? String((body as { detail: unknown }).detail) : `${response.status} ${response.statusText}`;
      throw new Error(detail);
    }
    return body;
  }, [token]);

  const load = useCallback(async () => {
    setBusy(true);
    try {
      setGateways(await api('/gateways') as Gateway[]);
      setMessage('Registry refreshed from Clever.');
    } catch (error) {
      setMessage(error instanceof Error ? error.message : String(error));
    } finally {
      setBusy(false);
    }
  }, [api]);

  async function login(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    try {
      const response = await fetch('/auth/login', {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ username, password })
      });
      const body = await response.json() as LoginResponse | { detail?: string };
      if (!response.ok || !('access_token' in body)) throw new Error('detail' in body ? body.detail ?? 'Login failed' : 'Login failed');
      setToken(body.access_token);
      setPassword('');
      setMessage(`Interactive ${body.token_use} established. Authorization is re-resolved from JDBC on every request.`);
    } catch (error) {
      setMessage(error instanceof Error ? error.message : String(error));
    } finally {
      setBusy(false);
    }
  }

  async function create(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    try {
      const payload: Record<string, unknown> = { name, url, transport: 'streamable-http', enabled: true, visibility };
      if (visibility === 'team') payload.team_id = teamId;
      await api('/gateways', { method: 'POST', body: JSON.stringify(payload) });
      setName(''); setUrl('');
      setGateways(await api('/gateways') as Gateway[]);
      setMessage('Gateway registered and its MCP snapshot was discovered.');
    } catch (error) {
      setMessage(error instanceof Error ? error.message : String(error));
    } finally {
      setBusy(false);
    }
  }

  async function mutate(path: string, method: string) {
    setBusy(true);
    try {
      await api(path, { method, body: method === 'POST' ? '{}' : undefined });
      setGateways(await api('/gateways') as Gateway[]);
      setMessage('Operation completed.');
    } catch (error) {
      setMessage(error instanceof Error ? error.message : String(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="shell">
      <header className="hero">
        <div>
          <p className="eyebrow">CLEVER · MCP 2026-07-28</p>
          <h1>Gateway control plane</h1>
          <p>Netty 4.2 · io_uring/epoll/NIO · HTTP/1.1/2/3 · virtual-thread business execution</p>
        </div>
        <div className="protocol-pill">Stateless data plane</div>
      </header>

      <section className="panel auth-stack">
        <div className="section-title"><div><p className="eyebrow">IDENTITY</p><h2>Interactive management session</h2></div></div>
        <form className="login-grid" onSubmit={login}>
          <label><span>Username / email</span><input value={username} autoComplete="username" onChange={event => setUsername(event.target.value)} /></label>
          <label><span>Password</span><input type="password" value={password} autoComplete="current-password" onChange={event => setPassword(event.target.value)} /></label>
          <button disabled={busy || !username || !password}>Sign in</button>
        </form>
        <div className="credential-divider"><span>or use a bearer credential</span></div>
        <div className="auth">
          <label><span>Session / API / bootstrap bearer</span><input type="password" value={token} autoComplete="off" onChange={event => setToken(event.target.value)} placeholder="Bearer token value" /></label>
          <button className="secondary" disabled={busy || !token} onClick={load}>Load registry</button>
        </div>
      </section>

      <section className="panel">
        <div className="section-title">
          <div><p className="eyebrow">BACKENDS</p><h2>Registered MCP gateways</h2></div>
          <button className="secondary" disabled={busy || !token} onClick={load}>Refresh view</button>
        </div>
        <div className="table-wrap"><table>
          <thead><tr><th>Gateway</th><th>Visibility</th><th>Tools</th><th>Prompts</th><th>Resources</th><th>Actions</th></tr></thead>
          <tbody>
            {gateways.map(gateway => <tr key={gateway.id}>
              <td><strong>{gateway.name}</strong><span className="url">{gateway.url}</span></td>
              <td><span className={`badge ${gateway.visibility}`}>{gateway.visibility}</span></td>
              <td>{gateway.tool_count}</td><td>{gateway.prompt_count}</td><td>{gateway.resource_count}</td>
              <td className="actions"><button className="secondary" disabled={busy} onClick={() => mutate(`/gateways/${gateway.id}/refresh`, 'POST')}>Discover</button><button className="danger" disabled={busy} onClick={() => mutate(`/gateways/${gateway.id}`, 'DELETE')}>Delete</button></td>
            </tr>)}
            {!gateways.length && <tr><td className="empty" colSpan={6}>No registry data loaded.</td></tr>}
          </tbody>
        </table></div>
      </section>

      <section className="panel">
        <div className="section-title"><div><p className="eyebrow">REGISTER</p><h2>Add MCP backend</h2></div></div>
        <form className="create-grid" onSubmit={create}>
          <label><span>Name</span><input required value={name} onChange={event => setName(event.target.value)} placeholder="payments-mcp" /></label>
          <label className="wide"><span>MCP endpoint</span><input required type="url" value={url} onChange={event => setUrl(event.target.value)} placeholder="https://mcp.example.com/mcp" /></label>
          <label><span>Visibility</span><select value={visibility} onChange={event => setVisibility(event.target.value as Gateway['visibility'])}><option value="public">public</option><option value="private">private</option><option value="team">team</option></select></label>
          {visibility === 'team' && <label><span>Team ID</span><input required value={teamId} onChange={event => setTeamId(event.target.value)} /></label>}
          <button disabled={busy || !token}>Register + discover</button>
        </form>
      </section>

      <footer className={message.toLowerCase().includes('error') || message.toLowerCase().includes('failed') ? 'status error' : 'status'}>{message}</footer>
    </main>
  );
}

createRoot(document.getElementById('root')!).render(<App />);
