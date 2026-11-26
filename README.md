# AI Interviewer SaaS

A voice-capable AI interviewer for software engineering interview practice.

## Stack

| Layer | Technology |
|---|---|
| Frontend | React 19 + TypeScript + Vite |
| Backend | Java 21 + Spring Boot 3.4 + Flyway |
| AI Service | Python 3.11 + FastAPI |
| Database | PostgreSQL 16 |
| Real-time audio | LiveKit + WebRTC (optional) |
| Container | Docker + Docker Compose |

---

## Quick Start (Mock Mode — No AI credentials required)

```bash
# 1. Copy and review environment file
cp .env.example .env

# 2. Build and start all services
docker compose up --build

# 3. Open the app
open http://localhost:5173
```

The app starts in **mock mode** — the AI service generates deterministic responses based on your resume and job description. No OpenAI key is needed.

---

## Environment Variables

Copy `.env.example` to `.env` and configure:

| Variable | Required | Description |
|---|---|---|
| `DATABASE_USER` | Yes | PostgreSQL username |
| `DATABASE_PASSWORD` | Yes | PostgreSQL password |
| `JWT_SECRET` | Yes | At least 32 random bytes |
| `INTERNAL_SERVICE_TOKEN` | Yes | Shared secret between backend and AI service |
| `AI_MODE` | No | `mock` (default) or `live` |
| `OPENAI_API_KEY` | For live AI | OpenAI API key |
| `LIVEKIT_URL` | For voice | LiveKit server URL |
| `LIVEKIT_CLIENT_URL` | For voice | WebSocket URL for browser |
| `LIVEKIT_API_KEY` | For voice | LiveKit API key |
| `LIVEKIT_API_SECRET` | For voice | LiveKit API secret |
| `GOOGLE_CLIENT_ID` | For Google login | Google OAuth client ID |

---

## Services

| Service | Local URL | Description |
|---|---|---|
| Frontend | http://localhost:5173 | React application |
| Backend | http://localhost:8080 | Spring Boot API |
| AI Service | http://localhost:8000 | Python FastAPI + AI engine |
| PostgreSQL | localhost:5432 | Database |
| LiveKit | localhost:7880 | WebRTC media server (dev mode) |

---

## Live AI Mode

Set `AI_MODE=live` and provide `OPENAI_API_KEY` in `.env`.

The AI service will use GPT-4o for interview orchestration. Evaluation, plan generation, and turn responses will use real model outputs.

**Note:** Live mode is not yet fully implemented in the AI service. The `/plan`, `/turn`, and `/evaluate` endpoints currently return 501 when `AI_MODE=live`.

---

## Voice Mode (LiveKit)

For real-time voice interviews:

1. Create a [LiveKit Cloud](https://cloud.livekit.io) account (free tier available)
2. Set `LIVEKIT_URL`, `LIVEKIT_CLIENT_URL`, `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET`
3. The Python agent will automatically activate

Without LiveKit credentials, the app falls back to browser-based speech recognition (Web Speech API) and text input.

---

## Interview Flow

1. Register or sign in
2. Upload a resume (PDF, DOCX, or TXT)
3. Paste a job description
4. Select interview type (Technical or Project-based), difficulty, and duration
5. Click "Generate interview plan" — the AI prepares questions
6. Click "Start Interview"
7. Answer questions by typing or using the Speak button
8. Click "End interview"
9. View your evaluation report
10. Download as PDF

---

## Development

### Backend only (requires local PostgreSQL)
```bash
# Set DATABASE_URL in environment, then:
cd /path/to/project
./mvnw spring-boot:run  # (not available locally — use Docker)
```

### Frontend only
```bash
cd frontend
npm install
npm run dev
# Proxies /api to http://localhost:8080
```

### Python AI service only
```bash
cd ai
pip install -r requirements.txt
uvicorn app:app --reload --port 8000
```

---

## API Endpoints

| Method | Path | Auth | Description |
|---|---|---|---|
| POST | /api/auth/register | None | Register with email/password |
| POST | /api/auth/login | None | Login |
| POST | /api/auth/google | None | Google Sign-In |
| GET | /api/auth/me | JWT | Current user |
| POST | /api/resumes | JWT | Upload resume |
| GET | /api/resumes | JWT | List resumes |
| DELETE | /api/resumes/{id} | JWT | Delete resume |
| POST | /api/interviews | JWT | Create interview |
| GET | /api/interviews | JWT | Interview history |
| GET | /api/interviews/{id} | JWT | Interview details |
| POST | /api/interviews/{id}/start | JWT | Start interview |
| POST | /api/interviews/{id}/turn | JWT | Submit answer |
| POST | /api/interviews/{id}/end | JWT | End interview |
| GET | /api/interviews/{id}/report | JWT | Get report |
| GET | /api/interviews/{id}/report.pdf | JWT | Download PDF |
| POST | /api/interviews/{id}/livekit-token | JWT | Get LiveKit token |
| POST | /api/internal/interviews/{id}/transcript-batch | Service token | Submit transcript |
| GET | /api/health | None | Health check |

---

## Architecture

See `docs/architecture.md` for the full system design, communication flow diagrams, and architecture decision records.

---

## Known Limitations (MVP)

- Live AI mode (`AI_MODE=live`) serves as a placeholder — LLM calls not yet wired
- No DOCX resume text extraction on the AI plan side (text is extracted at upload)
- PDF report uses basic monospace layout
- No resume library management UI (list and delete via API)
- No real-time interview duration enforcement (honour system)
- LiveKit agent is a basic wrapper — full context-aware interviewing requires live LLM integration
