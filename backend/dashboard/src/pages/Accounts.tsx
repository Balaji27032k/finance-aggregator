import { useState } from 'react';
import { Area, AreaChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import { Landmark, PencilLine, PiggyBank, Plus, Trash2, TriangleAlert, Wallet } from 'lucide-react';
import { api, type AccountLine, type NetWorth } from '../api';
import { inr, inrShort, longDate, shortDate } from '../format';
import { Card, ChartTip, ErrorBox, Money, Skeleton, useAsync } from '../ui';

const KINDS: Record<string, string> = {
  SAVINGS: 'Savings account',
  POST_OFFICE_SAVINGS: 'Post office savings',
  RECURRING_DEPOSIT: 'Recurring deposit',
  TIME_DEPOSIT: 'Time deposit / FD',
  PPF: 'PPF',
  NSC_KVP: 'NSC / KVP certificates',
  MONTHLY_INCOME_SCHEME: 'Monthly income scheme',
  MUTUAL_FUNDS: 'Mutual funds',
  STOCKS: 'Stocks',
  GOLD: 'Gold',
  CASH: 'Cash',
  LIABILITY: 'Money I owe',
  OTHER: 'Other',
  BANK: 'Bank account (from messages)',
};

function AddAccount({ onSaved }: { onSaved: (n: NetWorth) => void }) {
  const [name, setName] = useState('');
  const [kind, setKind] = useState('POST_OFFICE_SAVINGS');
  const [balance, setBalance] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function save(e: React.FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      onSaved(await api.addAccount({ name: name.trim(), kind, balance: Number(balance) }));
      setName('');
      setBalance('');
    } catch (err) {
      setError((err as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={save} style={{ display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center' }}>
      <input className="field" style={{ flex: '1 1 180px' }} placeholder="Name, e.g. Post Office Savings" value={name} maxLength={60}
        onChange={(e) => setName(e.target.value)} aria-label="Account name" />
      <select className="field" style={{ flex: '0 1 210px' }} value={kind} onChange={(e) => setKind(e.target.value)} aria-label="Kind">
        {Object.entries(KINDS).filter(([k]) => k !== 'BANK').map(([k, label]) => <option key={k} value={k}>{label}</option>)}
      </select>
      <input className="field" style={{ flex: '0 1 150px' }} placeholder="Balance (rupees)" inputMode="decimal" value={balance}
        onChange={(e) => setBalance(e.target.value)} aria-label="Balance" />
      <button className="btn primary" disabled={busy || !name.trim() || balance.trim() === '' || Number.isNaN(Number(balance))}>
        <Plus size={16} /> Add
      </button>
      {error && <div className="error" role="alert" style={{ flexBasis: '100%' }}>{error}</div>}
    </form>
  );
}

function AccountRow({ line, onChange }: { line: AccountLine; onChange: (n: NetWorth) => void }) {
  const [editing, setEditing] = useState(false);
  const [value, setValue] = useState('');
  const [error, setError] = useState<string | null>(null);
  const manual = line.source === 'MANUAL';

  async function run(action: () => Promise<NetWorth>) {
    setError(null);
    try {
      onChange(await action());
      setEditing(false);
    } catch (err) {
      setError((err as Error).message);
    }
  }

  return (
    <div className="row" style={{ flexWrap: 'wrap', opacity: line.included ? 1 : 0.55 }}>
      <span className="avatar" style={{ background: 'var(--surface-2)' }}>{manual ? <Wallet size={18} /> : <Landmark size={18} />}</span>
      <div className="grow">
        <div className="title">{line.name}</div>
        <div className="sub">
          {KINDS[line.kind] ?? line.kind} · {line.asOf ? `as of ${longDate(line.asOf)}` : 'no balance yet'}
          {' '}<span className="chip">{manual ? 'entered by you' : 'from messages'}</span>
        </div>
      </div>
      <div className="num" style={{ fontWeight: 600, minWidth: 110, textAlign: 'right' }}>
        {line.balance === null ? '-' : `${line.kind === 'LIABILITY' ? '-' : ''}${inr(line.balance, true)}`}
      </div>
      <label className="muted" style={{ display: 'flex', alignItems: 'center', gap: 6, fontSize: 12.5 }}>
        <input type="checkbox" checked={line.included} aria-label={`Count ${line.name} in net worth`}
          onChange={(e) => run(() => manual ? api.updateAccount(line.id as number, { includeInNetWorth: e.target.checked })
            : api.setFoundAccountIncluded(line.key as string, e.target.checked))} />
        counted
      </label>
      {manual && (
        <>
          <button className="btn" onClick={() => { setEditing(!editing); setValue(line.balance === null ? '' : String(line.balance)); }}
            aria-label={`Update balance of ${line.name}`}><PencilLine size={15} /></button>
          <button className="btn" aria-label={`Remove ${line.name}`}
            onClick={() => { if (window.confirm(`Remove ${line.name}? Its history stays in the database.`)) run(() => api.archiveAccount(line.id as number)); }}>
            <Trash2 size={15} />
          </button>
        </>
      )}
      {editing && (
        <form style={{ flexBasis: '100%', display: 'flex', gap: 8, paddingLeft: 50 }}
          onSubmit={(e) => { e.preventDefault(); run(() => api.setAccountBalance(line.id as number, Number(value))); }}>
          <input className="field" style={{ maxWidth: 180 }} inputMode="decimal" value={value} autoFocus placeholder="New balance, today"
            onChange={(e) => setValue(e.target.value)} aria-label="New balance" />
          <button className="btn primary" disabled={value.trim() === '' || Number.isNaN(Number(value))}>Save</button>
        </form>
      )}
      {error && <div className="error" role="alert" style={{ flexBasis: '100%', paddingLeft: 50 }}>{error}</div>}
    </div>
  );
}

export default function Accounts() {
  const [version, setVersion] = useState(0);
  const [override, setOverride] = useState<NetWorth | null>(null);
  const loaded = useAsync(() => api.networth(12), [version]);
  const n = override ?? loaded.data;

  function changed(next: NetWorth) {
    setOverride(next);
    setVersion((v) => v + 1);
  }

  const first = n?.history[0];
  const last = n?.history[n.history.length - 1];
  const change = first && last ? last.total - first.total : null;

  return (
    <>
      <div className="topbar">
        <div className="page-title">
          <h1>Accounts and net worth</h1>
          <p>Bank balances from your messages, plus accounts you enter yourself, such as the post office</p>
        </div>
      </div>
      {loaded.error && <ErrorBox message={loaded.error} />}
      {!n && !loaded.error && <div className="grid cols-3"><Skeleton /><Skeleton /><Skeleton /></div>}
      {n && (
        <div className="grid">
          <div className="grid cols-3">
            <Card className="stat hero">
              <div className="label"><PiggyBank size={16} /> Net worth</div>
              <div className="value num"><Money value={n.total} /></div>
              <div className="delta">{change === null ? '' : `${change >= 0 ? 'Up' : 'Down'} ${inr(Math.abs(change), true)} over ${n.history.length} months`}</div>
            </Card>
            <Card className="stat">
              <div className="label"><Landmark size={16} /> In bank accounts</div>
              <div className="value num"><Money value={n.fromMessages} /></div>
              <div className="delta">from the newest balance in each bank's messages</div>
            </Card>
            <Card className="stat">
              <div className="label"><Wallet size={16} /> Entered by you</div>
              <div className="value num"><Money value={n.entered} /></div>
              <div className="delta">post office, deposits, cash and the like</div>
            </Card>
          </div>

          {n.ownTransfers.hint && (
            <Card>
              <div style={{ display: 'flex', gap: 12, alignItems: 'flex-start' }}>
                <TriangleAlert size={20} className="spend" style={{ flexShrink: 0, marginTop: 2 }} />
                <div>
                  <strong>An account may be missing</strong>
                  <p className="muted" style={{ marginTop: 4 }}>
                    {inr(Math.abs(n.ownTransfers.notReceived), true)} {n.ownTransfers.notReceived > 0 ? 'was sent to' : 'arrived from'} your own accounts
                    between {shortDate(n.ownTransfers.from)} and {shortDate(n.ownTransfers.to)} with nothing matching on the other side.
                    An account that sends no messages, such as the post office, is the likely reason. Add it below and enter its balance.
                  </p>
                </div>
              </div>
            </Card>
          )}

          <Card title="Net worth over time" hint="month end">
            <div className="chart">
              <ResponsiveContainer width="100%" height="100%">
                <AreaChart data={n.history} margin={{ top: 6, right: 6, left: -10, bottom: 0 }}>
                  <defs>
                    <linearGradient id="gw" x1="0" y1="0" x2="0" y2="1">
                      <stop offset="0%" stopColor="#6366f1" stopOpacity={0.35} />
                      <stop offset="100%" stopColor="#6366f1" stopOpacity={0} />
                    </linearGradient>
                  </defs>
                  <CartesianGrid stroke="var(--border)" vertical={false} />
                  <XAxis dataKey="date" tickFormatter={shortDate} tickLine={false} axisLine={false} minTickGap={36} stroke="var(--faint)" />
                  <YAxis tickFormatter={inrShort} tickLine={false} axisLine={false} width={64} stroke="var(--faint)" />
                  <Tooltip content={<ChartTip />} labelFormatter={(l) => shortDate(String(l))} />
                  <Area type="monotone" dataKey="total" name="Net worth" stroke="#6366f1" strokeWidth={2} fill="url(#gw)" />
                </AreaChart>
              </ResponsiveContainer>
            </div>
            <p className="muted" style={{ marginTop: 8, fontSize: 12.5 }}>
              Earlier months use the balances printed in your bank messages and the balances you entered; an account counts from the first balance known for it.
            </p>
          </Card>

          <Card title="Accounts" hint={`${n.accounts.length} in total`}>
            <div className="rows">
              {n.accounts.length === 0 && <div className="empty">No accounts yet</div>}
              {n.accounts.map((a) => <AccountRow key={a.key ?? `m${a.id}`} line={a} onChange={changed} />)}
            </div>
          </Card>

          <Card title="Add an account" hint="for money the messages cannot show">
            <AddAccount onSaved={changed} />
            <p className="muted" style={{ marginTop: 10, fontSize: 12.5 }}>
              Update the balance now and then with the pencil; each entry is dated, so earlier months stay right. "Money I owe" counts against your net worth.
            </p>
          </Card>
        </div>
      )}
    </>
  );
}
