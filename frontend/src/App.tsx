import { useEffect, useRef, useState } from 'react';
import { LiveKitRoom, RoomAudioRenderer, useRoomContext } from '@livekit/components-react';
import '@livekit/components-styles';

type AnyObj = Record<string, unknown>;
declare global { interface Window { google?: AnyObj } }

// ── API helper ────────────────────────────────────────────────────────────────

async function call(path: string, token: string, init: RequestInit = {}): Promise<AnyObj> {
  const headers: Record<string, string> = {};
  if (!(init.body instanceof FormData)) headers['Content-Type'] = 'application/json';
  if (token) headers['Authorization'] = `Bearer ${token}`;

  const res = await fetch(`/api${path}`, { ...init, headers: { ...headers, ...init.headers as Record<string,string> } });
  if (!res.ok) {
    const e = await res.json().catch(() => ({})) as AnyObj;
    throw new Error((e.error as string) || `Request failed (${res.status})`);
  }
  if (res.headers.get('content-type')?.includes('pdf')) {
    return res.blob() as unknown as AnyObj;
  }
  return res.json();
}

// ── Types ─────────────────────────────────────────────────────────────────────

interface Interview extends AnyObj {
  id: string;
  status: string;
  difficulty: string;
  interview_type: string;
  duration_minutes: number;
  overall_score?: number;
  technical_score?: number;
  problem_solving_score?: number;
  project_depth_score?: number;
  communication_score?: number;
  passed?: boolean;
  transcript?: { sequence_number: number; speaker: string; text: string }[];
  strengths?: string[];
  weaknesses?: string[];
  suggestions?: string[];
}

interface Resume extends AnyObj { id: string; filename: string; }

// ── Mic Control ───────────────────────────────────────────────────────────────

function MicControl() {
  const room = useRoomContext();
  const [enabled, setEnabled] = useState(false);
  const toggle = async () => {
    await room.localParticipant.setMicrophoneEnabled(!enabled);
    setEnabled(!enabled);
  };
  return (
    <button type="button" className={`mic-btn ${enabled ? 'active' : ''}`} onClick={toggle}>
      {enabled ? '🎙 Mic on' : '🎙 Enable mic'}
    </button>
  );
}

// ── Score Badge ───────────────────────────────────────────────────────────────

function Score({ label, value }: { label: string; value?: number }) {
  if (value == null) return null;
  const color = value >= 70 ? '#16a34a' : value >= 50 ? '#d97706' : '#dc2626';
  return (
    <div className="score-item">
      <span className="score-label">{label}</span>
      <span className="score-value" style={{ color }}>{value}</span>
    </div>
  );
}

// ── Main App ──────────────────────────────────────────────────────────────────

export default function App() {
  const [token, setToken]       = useState(localStorage.getItem('token') || '');
  const [email, setEmail]       = useState('');
  const [password, setPassword] = useState('');
  const [isRegister, setRegister] = useState(false);
  const [error, setError]       = useState('');
  const [loading, setLoading]   = useState(false);

  const [resumes, setResumes]   = useState<Resume[]>([]);
  const [history, setHistory]   = useState<Interview[]>([]);
  const [current, setCurrent]   = useState<Interview | null>(null);
  const [voice, setVoice]       = useState<AnyObj | null>(null);

  // Interview config form
  const [resumeId, setResumeId]       = useState('');
  const [jobDesc, setJobDesc]         = useState('');
  const [difficulty, setDifficulty]   = useState('INTERMEDIATE');
  const [iType, setIType]             = useState('TECHNICAL');
  const [duration, setDuration]       = useState(30);
  const [answer, setAnswer]           = useState('');

  const transcriptEndRef = useRef<HTMLDivElement>(null);

  // Load data when logged in
  const refresh = async (t = token) => {
    const [h, r] = await Promise.all([call('/interviews', t), call('/resumes', t)]);
    setHistory(h as unknown as Interview[]);
    setResumes(r as unknown as Resume[]);
  };

  useEffect(() => {
    if (token) refresh().catch(e => setError((e as Error).message));
  }, [token]);

  useEffect(() => {
    transcriptEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [current?.transcript]);

  // Google Sign-In
  useEffect(() => {
    if (token || !import.meta.env.VITE_GOOGLE_CLIENT_ID) return;
    const timer = window.setInterval(() => {
      if (!(window.google as AnyObj)?.accounts?.id) return;
      window.clearInterval(timer);
      (window.google as AnyObj & { accounts: { id: { initialize: (o: AnyObj) => void; renderButton: (el: HTMLElement, o: AnyObj) => void } } }).accounts.id.initialize({
        client_id: import.meta.env.VITE_GOOGLE_CLIENT_ID,
        callback: async (response: AnyObj) => {
          try {
            const data = await call('/auth/google', '', { method: 'POST', body: JSON.stringify({ credential: response.credential }) });
            localStorage.setItem('token', data.token as string);
            setToken(data.token as string);
            setError('');
          } catch (e) { setError((e as Error).message); }
        },
      });
      const target = document.getElementById('google-signin');
      if (target) (window.google as AnyObj & { accounts: { id: { renderButton: (el: HTMLElement, o: AnyObj) => void } } }).accounts.id.renderButton(target, { theme: 'outline', size: 'large', text: 'continue_with', width: 320 });
    }, 100);
    return () => window.clearInterval(timer);
  }, [token]);

  // ── Auth ──────────────────────────────────────────────────────────────────

  const auth = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true);
    setError('');
    try {
      const data = await call(`/auth/${isRegister ? 'register' : 'login'}`, '', {
        method: 'POST', body: JSON.stringify({ email, password })
      });
      localStorage.setItem('token', data.token as string);
      setToken(data.token as string);
    } catch (e) { setError((e as Error).message); }
    finally { setLoading(false); }
  };

  const logout = () => { localStorage.removeItem('token'); setToken(''); setCurrent(null); setHistory([]); setResumes([]); };

  // ── Resume ────────────────────────────────────────────────────────────────

  const uploadResume = async (e: React.ChangeEvent<HTMLInputElement>) => {
    if (!e.target.files?.[0]) return;
    const fd = new FormData();
    fd.append('file', e.target.files[0]);
    setError('');
    try {
      await call('/resumes', token, { method: 'POST', body: fd });
      await refresh();
      e.target.value = '';
    } catch (e) { setError((e as Error).message); }
  };

  // ── Interview creation ────────────────────────────────────────────────────

  const createInterview = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true);
    setError('');
    try {
      const x = await call('/interviews', token, {
        method: 'POST',
        body: JSON.stringify({ resumeId, jobDescription: jobDesc, difficulty, interviewType: iType, durationMinutes: duration })
      }) as Interview;
      setCurrent(x);
      await refresh();
    } catch (e) { setError((e as Error).message); }
    finally { setLoading(false); }
  };

  // ── Interview controls ────────────────────────────────────────────────────

  const openInterview = async (id: string) => {
    setError('');
    try { setCurrent(await call(`/interviews/${id}`, token) as Interview); }
    catch (e) { setError((e as Error).message); }
  };

  const startInterview = async () => {
    if (!current) return;
    setError('');
    setLoading(true);
    try {
      const x = await call(`/interviews/${current.id}/start`, token, { method: 'POST' }) as Interview;
      setCurrent(x);
      // Speak first question
      const first = x.transcript?.find(t => t.speaker === 'INTERVIEWER');
      if (first) speak(first.text);
      // Try LiveKit
      const lk = await call(`/interviews/${current.id}/livekit-token`, token, { method: 'POST' });
      setVoice(lk.enabled ? lk : null);
    } catch (e) { setError((e as Error).message); }
    finally { setLoading(false); }
  };

  const submitTurn = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!current || !answer.trim()) return;
    setLoading(true);
    setError('');
    try {
      const data = await call(`/interviews/${current.id}/turn`, token, {
        method: 'POST', body: JSON.stringify({ text: answer })
      });
      setAnswer('');
      const x = await call(`/interviews/${current.id}`, token) as Interview;
      setCurrent(x);
      speak(data.response as string);
    } catch (e) { setError((e as Error).message); }
    finally { setLoading(false); }
  };

  const endInterview = async () => {
    if (!current || !confirm('End the interview? The session will be evaluated.')) return;
    setLoading(true);
    setError('');
    try {
      const x = await call(`/interviews/${current.id}/end`, token, { method: 'POST' }) as Interview;
      setCurrent(x);
      setVoice(null);
      await refresh();
    } catch (e) { setError((e as Error).message); }
    finally { setLoading(false); }
  };

  // ── Speech helpers ────────────────────────────────────────────────────────

  const speak = (text: string) => {
    window.speechSynthesis?.cancel();
    window.speechSynthesis?.speak(new SpeechSynthesisUtterance(text));
  };

  const startSpeechRecognition = () => {
    const SpeechRecognition = (window as AnyObj).SpeechRecognition || (window as AnyObj).webkitSpeechRecognition;
    if (!SpeechRecognition) {
      setError('Speech recognition not available in this browser — type your answer instead.');
      return;
    }
    const rec = new (SpeechRecognition as new () => SpeechRecognition)();
    rec.lang = 'en-US';
    rec.continuous = false;
    rec.interimResults = false;
    rec.onresult = (event: SpeechRecognitionEvent) => {
      const transcript = event.results[0][0].transcript;
      setAnswer(prev => prev ? `${prev} ${transcript}` : transcript);
    };
    rec.onerror = () => setError('Could not capture speech. Check microphone permissions and try again.');
    rec.start();
  };

  // ── PDF download ──────────────────────────────────────────────────────────

  const downloadPdf = async (id: string) => {
    try {
      const blob = await call(`/interviews/${id}/report.pdf`, token) as unknown as Blob;
      const a = document.createElement('a');
      a.href = URL.createObjectURL(blob);
      a.download = `interview-${id}.pdf`;
      a.click();
      URL.revokeObjectURL(a.href);
    } catch (e) { setError((e as Error).message); }
  };

  // ── Auth screen ───────────────────────────────────────────────────────────

  if (!token) return (
    <main className="auth-wrap">
      <section className="card auth-card">
        <div className="eyebrow">INTERVIEW STUDIO</div>
        <h1>Practice with purpose.</h1>
        <p className="muted">Prepare for your next technical interview with an AI interviewer that adapts to your profile.</p>
        <form onSubmit={auth}>
          <label>Email<input required type="email" value={email} onChange={e => setEmail(e.target.value)} autoComplete="email" /></label>
          <label>Password<input required minLength={8} type="password" value={password} onChange={e => setPassword(e.target.value)} autoComplete={isRegister ? 'new-password' : 'current-password'} /></label>
          <button disabled={loading}>{loading ? 'Please wait…' : (isRegister ? 'Create account' : 'Sign in')}</button>
        </form>
        <button className="link" onClick={() => setRegister(!isRegister)}>
          {isRegister ? 'Already have an account? Sign in' : "Don't have an account? Create one"}
        </button>
        {import.meta.env.VITE_GOOGLE_CLIENT_ID && <div id="google-signin" className="google-btn" />}
        {error && <p className="error-msg">{error}</p>}
      </section>
    </main>
  );

  // ── Main app ──────────────────────────────────────────────────────────────

  const isActive = current?.status === 'IN_PROGRESS';
  const isEvaluated = current?.status === 'EVALUATED';

  return (
    <main className="app-layout">
      <header className="app-header">
        <div>
          <div className="eyebrow">INTERVIEW STUDIO</div>
          <span className="header-tagline">Your AI interview companion</span>
        </div>
        <button className="btn-secondary" onClick={logout}>Sign out</button>
      </header>

      {error && (
        <div className="banner error-banner" role="alert" onClick={() => setError('')}>
          {error} <span>×</span>
        </div>
      )}

      <div className="main-grid">
        {/* ── Setup panel ── */}
        <section className="card setup-panel">
          <h2>New Interview</h2>
          <form onSubmit={createInterview}>
            <fieldset>
              <legend>Resume</legend>
              <label className="file-label">
                Upload resume (PDF, DOCX, TXT)
                <input type="file" accept=".pdf,.docx,.txt,.md" onChange={uploadResume} />
              </label>
              <select value={resumeId} onChange={e => setResumeId(e.target.value)} required>
                <option value="">Select uploaded resume</option>
                {resumes.map(r => <option key={r.id} value={r.id}>{r.filename}</option>)}
              </select>
            </fieldset>

            <fieldset>
              <legend>Job Description</legend>
              <textarea rows={5} value={jobDesc} onChange={e => setJobDesc(e.target.value)}
                required placeholder="Paste the full job description here…" />
            </fieldset>

            <fieldset>
              <legend>Configuration</legend>
              <div className="config-row">
                <label>Type
                  <select value={iType} onChange={e => setIType(e.target.value)}>
                    <option value="TECHNICAL">Technical</option>
                    <option value="PROJECT">Project-based</option>
                  </select>
                </label>
                <label>Difficulty
                  <select value={difficulty} onChange={e => setDifficulty(e.target.value)}>
                    <option value="BEGINNER">Beginner</option>
                    <option value="INTERMEDIATE">Intermediate</option>
                    <option value="ADVANCED">Advanced</option>
                  </select>
                </label>
                <label>Duration
                  <select value={duration} onChange={e => setDuration(+e.target.value)}>
                    <option value={15}>15 min</option>
                    <option value={30}>30 min</option>
                    <option value={45}>45 min</option>
                    <option value={60}>60 min</option>
                  </select>
                </label>
              </div>
            </fieldset>

            <button disabled={loading}>{loading ? 'Generating plan…' : 'Generate interview plan'}</button>
          </form>
        </section>

        {/* ── History panel ── */}
        <section className="card history-panel">
          <h2>Interview History</h2>
          {history.length === 0
            ? <p className="muted empty-state">Your completed sessions will appear here.</p>
            : history.map(h => (
              <button key={h.id as string} className="history-item" onClick={() => openInterview(h.id as string)}>
                <div className="history-meta">
                  <span className="tag">{h.interview_type as string}</span>
                  <span className="tag">{h.difficulty as string}</span>
                  <span className="tag">{h.duration_minutes as number} min</span>
                </div>
                <div className="history-status">
                  <strong className={`status-badge status-${(h.status as string).toLowerCase()}`}>{h.status as string}</strong>
                  {h.overall_score != null && <small>Score: {h.overall_score as number}</small>}
                </div>
              </button>
            ))
          }
        </section>
      </div>

      {/* ── Session panel ── */}
      {current && (
        <section className="card session-panel">
          <div className="session-header">
            <div>
              <span className={`status-badge status-${current.status.toLowerCase()}`}>{current.status}</span>
              <h2 style={{ marginTop: 8 }}>Interview Session</h2>
              <p className="muted">
                {current.interview_type} · {current.difficulty} · {current.duration_minutes} minutes
              </p>
            </div>
            <button className="btn-secondary" onClick={() => { setCurrent(null); setVoice(null); }}>Close</button>
          </div>

          {/* Focus areas from plan */}
          {current.plan && (
            <div className="focus-areas">
              <span className="eyebrow">Focus areas</span>
              <div className="tags">
                {((current.plan as AnyObj).focus_areas as string[] || []).map((f, i) => (
                  <span key={i} className="tag">{f}</span>
                ))}
              </div>
            </div>
          )}

          {/* Mock mode notice */}
          {current.status === 'IN_PROGRESS' && (
            <div className="banner info-banner">
              <strong>Development mode</strong> — Responses are generated by the mock AI engine.
              Configure <code>OPENAI_API_KEY</code> and <code>AI_MODE=live</code> for real AI interviews.
              LiveKit voice requires additional credentials.
            </div>
          )}

          {/* LiveKit room */}
          {voice && current.status === 'IN_PROGRESS' && (
            <LiveKitRoom serverUrl={voice.url as string} token={voice.token as string} connect audio video={false}>
              <RoomAudioRenderer />
              <div className="livekit-controls"><MicControl /></div>
            </LiveKitRoom>
          )}

          {/* Controls */}
          {current.status === 'READY' && (
            <button onClick={startInterview} disabled={loading} className="start-btn">
              {loading ? 'Starting…' : '▶ Start Interview'}
            </button>
          )}

          {/* Answer form */}
          {isActive && (
            <form onSubmit={submitTurn} className="answer-form">
              <label>Your answer
                <textarea rows={4} value={answer} onChange={e => setAnswer(e.target.value)}
                  required placeholder="Type your response or use the Speak button" />
              </label>
              <div className="answer-actions">
                <button type="button" className="btn-secondary" onClick={startSpeechRecognition}>
                  🎤 Speak answer
                </button>
                <button disabled={loading || !answer.trim()}>
                  {loading ? 'Sending…' : 'Submit answer'}
                </button>
                <button type="button" className="btn-danger" onClick={endInterview} disabled={loading}>
                  End interview
                </button>
              </div>
            </form>
          )}

          {/* Transcript */}
          {current.transcript && current.transcript.length > 0 && (
            <div className="transcript">
              <h3>Conversation</h3>
              <div className="transcript-list">
                {current.transcript.map(t => (
                  <div key={t.sequence_number} className={`transcript-entry ${t.speaker.toLowerCase()}`}>
                    <span className="speaker-label">{t.speaker === 'CANDIDATE' ? 'You' : 'Interviewer'}</span>
                    <p>{t.text}</p>
                  </div>
                ))}
                <div ref={transcriptEndRef} />
              </div>
            </div>
          )}

          {/* Evaluation results */}
          {isEvaluated && (
            <div className="evaluation">
              <h3>Evaluation Report</h3>
              <div className="scores-grid">
                <Score label="Overall" value={current.overall_score} />
                <Score label="Technical" value={current.technical_score} />
                <Score label="Problem Solving" value={current.problem_solving_score} />
                <Score label="Project Depth" value={current.project_depth_score} />
                <Score label="Communication" value={current.communication_score} />
              </div>
              <div className={`verdict ${current.passed ? 'pass' : 'fail'}`}>
                {current.passed ? '✓ Pass' : '✗ Fail'}
              </div>

              {current.strengths && (current.strengths as string[]).length > 0 && (
                <div className="eval-section">
                  <h4>Strengths</h4>
                  <ul>{(current.strengths as string[]).map((s, i) => <li key={i}>{s}</li>)}</ul>
                </div>
              )}
              {current.weaknesses && (current.weaknesses as string[]).length > 0 && (
                <div className="eval-section">
                  <h4>Areas to improve</h4>
                  <ul>{(current.weaknesses as string[]).map((s, i) => <li key={i}>{s}</li>)}</ul>
                </div>
              )}
              {current.suggestions && (current.suggestions as string[]).length > 0 && (
                <div className="eval-section">
                  <h4>Suggestions</h4>
                  <ul>{(current.suggestions as string[]).map((s, i) => <li key={i}>{s}</li>)}</ul>
                </div>
              )}

              <button onClick={() => downloadPdf(current.id)}>⬇ Download PDF Report</button>
            </div>
          )}

          {(current.status === 'PLAN_FAILED' || current.status === 'EVALUATION_FAILED' || current.status === 'FAILED') && (
            <div className="banner error-banner">
              {current.status === 'PLAN_FAILED' && 'Interview plan generation failed. Check that the AI service is running and try creating a new interview.'}
              {current.status === 'EVALUATION_FAILED' && 'Evaluation failed. The transcript is preserved — evaluation can be retried.'}
              {current.status === 'FAILED' && 'The interview session failed unexpectedly. Your transcript may be partially saved.'}
            </div>
          )}
        </section>
      )}
    </main>
  );
}
