import { useCallback, useEffect, useState } from 'react';
import { BrowserRouter, NavLink, Route, Routes } from 'react-router-dom';
import { Activity, LayoutDashboard, LineChart, ListOrdered, LogOut, Moon, Sparkles, Sun, TrendingUp, Users, Wallet } from 'lucide-react';
import { api, setUnauthorizedListener, type Me } from './api';
import { RangeProvider } from './range';
import Login from './pages/Login';
import People from './pages/People';
import Overview from './pages/Overview';
import Insights from './pages/Insights';
import Transactions from './pages/Transactions';
import Accounts from './pages/Accounts';
import Ask from './pages/Ask';
import DataHealth from './pages/DataHealth';

type Theme = 'dark' | 'light';

function useTheme(): [Theme, () => void] {
  const [theme, setTheme] = useState<Theme>(() => {
    const saved = localStorage.getItem('finance.theme');
    if (saved === 'light' || saved === 'dark') return saved;
    return window.matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
  });
  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    localStorage.setItem('finance.theme', theme);
  }, [theme]);
  return [theme, () => setTheme((t) => (t === 'dark' ? 'light' : 'dark'))];
}

export default function App() {
  const [theme, toggleTheme] = useTheme();
  const [me, setMe] = useState<Me | null | undefined>(undefined);
  const user = me === undefined || me === null ? me : me.username;

  useEffect(() => {
    setUnauthorizedListener(() => setMe(null));
    api.me().then(setMe).catch(() => setMe(null));
  }, []);

  const signOut = useCallback(async () => {
    try {
      await api.logout();
    } finally {
      setMe(null);
    }
  }, []);

  if (user === undefined) return <div className="login"><div className="muted">Loading...</div></div>;
  if (user === null || me === null || me === undefined) return <Login onSignedIn={setMe} />;

  return (
    <BrowserRouter>
      <RangeProvider>
        <div className="app">
          <nav className="sidebar" aria-label="Main">
            <div className="brand">
              <span className="brand-mark"><TrendingUp size={18} /></span>
              Finance
            </div>
            <NavLink to="/" end className="nav-link"><LayoutDashboard size={18} /><span>Overview</span></NavLink>
            <NavLink to="/insights" className="nav-link"><LineChart size={18} /><span>Insights</span></NavLink>
            <NavLink to="/transactions" className="nav-link"><ListOrdered size={18} /><span>Transactions</span></NavLink>
            <NavLink to="/accounts" className="nav-link"><Wallet size={18} /><span>Accounts</span></NavLink>
            <NavLink to="/ask" className="nav-link"><Sparkles size={18} /><span>Ask AI</span></NavLink>
            <NavLink to="/data" className="nav-link"><Activity size={18} /><span>Data health</span></NavLink>
            <NavLink to="/people" className="nav-link"><Users size={18} /><span>{me.owner ? 'People' : 'My account'}</span></NavLink>
            <div className="sidebar-foot">
              <button className="nav-link nav-button" onClick={toggleTheme} aria-label="Switch theme">
                {theme === 'dark' ? <Sun size={18} /> : <Moon size={18} />}
                <span>{theme === 'dark' ? 'Light mode' : 'Dark mode'}</span>
              </button>
              <button className="nav-link nav-button" onClick={signOut} aria-label="Sign out">
                <LogOut size={18} /><span>Sign out ({user})</span>
              </button>
            </div>
          </nav>
          <main className="main">
            <Routes>
              <Route path="/" element={<Overview />} />
              <Route path="/insights" element={<Insights />} />
              <Route path="/transactions" element={<Transactions />} />
              <Route path="/accounts" element={<Accounts />} />
              <Route path="/ask" element={<Ask />} />
              <Route path="/data" element={<DataHealth />} />
              <Route path="/people" element={<People me={me} />} />
              <Route path="*" element={<Overview />} />
            </Routes>
          </main>
        </div>
      </RangeProvider>
    </BrowserRouter>
  );
}
