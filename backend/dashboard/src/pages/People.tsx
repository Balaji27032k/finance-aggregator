import { useState } from 'react';
import { Copy, KeyRound, UserPlus, UserX } from 'lucide-react';
import { api, type Me, type NewPersonCredentials, type Person } from '../api';
import { Card, ErrorBox, Skeleton, useAsync } from '../ui';

function CopyValue({ label, value }: { label: string; value: string }) {
  return (
    <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
      <span className="muted" style={{ minWidth: 140 }}>{label}</span>
      <code style={{ fontSize: 15 }}>{value}</code>
      <button className="btn" type="button" aria-label={`Copy ${label}`} onClick={() => navigator.clipboard?.writeText(value)}>
        <Copy size={14} />
      </button>
    </div>
  );
}

function ChangePassword() {
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);
  const [busy, setBusy] = useState(false);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setMessage(null);
    try {
      await api.changePassword(current, next);
      setCurrent('');
      setNext('');
      setMessage({ ok: true, text: 'Password changed. Other dashboard sessions were signed out.' });
    } catch (err) {
      setMessage({ ok: false, text: (err as Error).message });
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={save} style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
      <input className="field" type="password" style={{ flex: '1 1 200px' }} placeholder="Current password" autoComplete="current-password"
        value={current} onChange={(e) => setCurrent(e.target.value)} aria-label="Current password" />
      <input className="field" type="password" style={{ flex: '1 1 200px' }} placeholder="New password (10+ characters)" autoComplete="new-password"
        value={next} onChange={(e) => setNext(e.target.value)} aria-label="New password" />
      <button className="btn primary" disabled={busy || !current || next.length < 10}><KeyRound size={16} /> Change</button>
      {message && (
        message.ok
          ? <div className="muted" role="status" style={{ flexBasis: '100%' }}>{message.text}</div>
          : <div className="error" role="alert" style={{ flexBasis: '100%' }}>{message.text}</div>
      )}
    </form>
  );
}

function AddPerson({ onAdded }: { onAdded: (c: NewPersonCredentials) => void }) {
  const [username, setUsername] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      onAdded(await api.addPerson(username.trim(), displayName.trim()));
      setUsername('');
      setDisplayName('');
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={save} style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
      <input className="field" style={{ flex: '1 1 180px' }} placeholder="Username, e.g. priya" value={username} maxLength={40}
        onChange={(e) => setUsername(e.target.value)} aria-label="Username" />
      <input className="field" style={{ flex: '1 1 180px' }} placeholder="Display name (optional)" value={displayName} maxLength={60}
        onChange={(e) => setDisplayName(e.target.value)} aria-label="Display name" />
      <button className="btn primary" disabled={busy || username.trim().length < 3}><UserPlus size={16} /> Add person</button>
      {error && <div className="error" role="alert" style={{ flexBasis: '100%' }}>{error}</div>}
    </form>
  );
}

function PersonRow({ person, onChanged, onSecret }: {
  person: Person;
  onChanged: () => void;
  onSecret: (title: string, rows: { label: string; value: string }[]) => void;
}) {
  const [error, setError] = useState<string | null>(null);

  async function run(action: () => Promise<void>) {
    setError(null);
    try {
      await action();
    } catch (err) {
      setError((err as Error).message);
    }
  }

  return (
    <div style={{ padding: '10px 0', borderBottom: '1px solid var(--border, #2a2f3a)' }}>
      <div style={{ display: 'flex', gap: 10, alignItems: 'center', flexWrap: 'wrap' }}>
        <strong>{person.displayName || person.username}</strong>
        <span className="muted">@{person.username}</span>
        {person.owner && <span className="pill flat">owner</span>}
        {person.disabled && <span className="pill flat">disabled</span>}
        <span style={{ flex: 1 }} />
        {!person.owner && !person.disabled && (
          <>
            <button className="btn" onClick={() => run(async () => {
              const r = await api.resetPairingCode(person.id);
              onSecret(`New pairing code for ${person.username}`, [{ label: 'Pairing code', value: r.pairingCode }]);
            })}>New pairing code</button>
            <button className="btn" onClick={() => run(async () => {
              const r = await api.resetPassword(person.id);
              onSecret(`New temporary password for ${person.username}`, [{ label: 'Temporary password', value: r.temporaryPassword }]);
            })}>Reset password</button>
            <button className="btn" onClick={() => {
              if (!window.confirm(`Disable ${person.username}? Their phones, dashboard sessions and chatbot connections stop working. Their data is kept.`)) return;
              void run(async () => { await api.disablePerson(person.id); onChanged(); });
            }}><UserX size={14} /> Disable</button>
          </>
        )}
      </div>
      {error && <div className="error" role="alert">{error}</div>}
    </div>
  );
}

function Manage() {
  const [version, setVersion] = useState(0);
  const [secret, setSecret] = useState<{ title: string; rows: { label: string; value: string }[] } | null>(null);
  const loaded = useAsync(() => api.people(), [version]);

  return (
    <>
      <Card title="People" hint="each person sees only their own data">
        {loaded.error && <ErrorBox message={loaded.error} />}
        {!loaded.data && !loaded.error && <Skeleton height={80} />}
        {loaded.data?.map((p) => (
          <PersonRow key={p.id} person={p} onChanged={() => setVersion((v) => v + 1)} onSecret={(title, rows) => setSecret({ title, rows })} />
        ))}
      </Card>
      {secret && (
        <Card title={secret.title} hint="shown once, so copy it now">
          <div style={{ display: 'grid', gap: 8 }}>
            {secret.rows.map((r) => <CopyValue key={r.label} label={r.label} value={r.value} />)}
            <button className="btn" style={{ justifySelf: 'start' }} onClick={() => setSecret(null)}>Done</button>
          </div>
        </Card>
      )}
      <Card title="Add a person" hint="gets their own login, phone code and chatbot access">
        <AddPerson onAdded={(c) => {
          setVersion((v) => v + 1);
          setSecret({
            title: `${c.user.username} is ready`,
            rows: [
              { label: 'Username', value: c.user.username },
              { label: 'Temporary password', value: c.temporaryPassword },
              { label: 'Pairing code (phone)', value: c.pairingCode },
            ],
          });
        }} />
      </Card>
    </>
  );
}

export default function People({ me }: { me: Me }) {
  return (
    <>
      <div className="topbar">
        <div className="page-title">
          <h1>{me.owner ? 'People' : 'My account'}</h1>
          <p>Signed in as {me.displayName || me.username}{me.owner ? ' (owner)' : ''}</p>
        </div>
      </div>
      <div className="grid">
        {me.owner && <Manage />}
        {me.owner
          ? <Card title="My password"><span className="muted">The owner password is set in the server settings (ADMIN_PASSWORD_HASH on Render).</span></Card>
          : <Card title="Change my password"><ChangePassword /></Card>}
      </div>
    </>
  );
}
