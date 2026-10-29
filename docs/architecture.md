# System Architecture — AI Interviewer SaaS

**Status:** IN PROGRESS (Step 2 of 7)
**Last Updated:** 2026-10-29

---

## 1. Component Overview

```
┌─────────────────────────────────────────────────────────────────┐
│                      CANDIDATE BROWSER                          │
│                   React + TypeScript + Vite                      │
│                                                                  │
│  ┌──────────────┐  ┌───────────────┐  ┌──────────────────────┐  │
│  │ App UI       │  │ Interview     │  │ Audio I/O            │  │
│  │ (REST calls) │  │ Room UI       │  │ (WebRTC via LiveKit) │  │
│  └──────┬───────┘  └───────┬───────┘  └──────────┬───────────┘  │
└─────────┼──────────────────┼─────────────────────┼──────────────┘
          │ HTTPS/REST       │ HTTPS               │ WebRTC
          │                  │                     │
          ▼                  │                     ▼
┌──────────────────┐         │           ┌──────────────────┐
│  SPRING BOOT     │         │           │  LIVEKIT SERVER   │
│  BACKEND         │◄────────┘           │  (Media Router)   │
│                  │                     │                    │
│  • Auth          │    Internal HTTP    │  • Room mgmt       │
│  • Interview CRUD│◄──────────────────► │  • WebRTC SFU      │
│  • Resume mgmt   │    (Server SDK)     │  • Agent dispatch   │
│  • Reports       │                     │  • Audio routing    │
│  • Authorization │                     └────────┬───────────┘
└───┬──────┬───────┘                              │
    │      │                              LiveKit Agent
    │      │                              Framework
    ▼      ▼                                      │
┌──────┐ ┌──────────┐                    ┌────────▼──────────┐
│ PG   │ │ Object   │                    │  PYTHON AI ENGINE  │
│ SQL  │ │ Storage  │                    │  (LiveKit Agent)   │
│      │ │ (S3)     │                    │                    │
└──────┘ └──────────┘                    │  • STT pipeline    │
                                         │  • Interview engine │
                                         │  • TTS pipeline    │
                                         │  • Context mgmt    │
                                         └────────┬───────────┘
                                                  │
                                         ┌────────▼───────────┐
                                         │  EXTERNAL MODELS   │
                                         │  • STT provider    │
                                         │  • LLM provider    │
                                         │  • TTS provider    │
                                         └────────────────────┘
```

---

## 2. Communication Paths

See detailed analysis in the sections below. Summary table:

| # | Path | Protocol | Sync/Async | Auth |
|---|------|----------|------------|------|
| C1 | Browser → Spring Boot | HTTPS/REST | Sync | JWT |
| C2 | Browser → LiveKit | WebRTC + LiveKit SDK | Persistent | LiveKit token |
| C3 | Spring Boot → LiveKit | LiveKit Server SDK (HTTP) | Sync | API key/secret |
| C4 | Spring Boot → Python AI | Internal HTTP (REST) | Sync + Async (webhooks) | Service token |
| C5 | Python Agent ↔ LiveKit | LiveKit Agent Framework | Persistent | Agent API key |
| C6 | Python Agent → Models | HTTPS (streaming) | Streaming | API keys |
| C7 | Spring Boot → PostgreSQL | JDBC (HikariCP) | Sync | Connection credentials |
| C8 | Spring Boot → Object Storage | S3 SDK (HTTP) | Sync | IAM/access keys |
| C9 | LiveKit → Spring Boot | Webhooks (HTTPS POST) | Async | Webhook secret |

---

## 3. Detailed Communication Paths

### C1: Browser ↔ Spring Boot Backend

**Purpose:** All application-level interactions — auth, interview CRUD, reports, history.

| Attribute | Detail |
|---|---|
| Sender | Browser (React) |
| Receiver | Spring Boot |
| Protocol | HTTPS / REST (JSON) |
| Sync/Async | Synchronous request-response |
| Auth | JWT bearer token (obtained via login or Google OAuth) |

**Information Exchanged:**
- Login/register credentials → JWT tokens
- Resume upload (multipart) → upload confirmation + resume ID
- Job description text → stored reference
- Interview config (difficulty, duration, JD ref, resume ref) → interview ID
- Request to join interview → LiveKit room token (see Flow F3)
- Interview history queries → list of past interviews
- Report requests → evaluation data
- PDF download requests → PDF binary

**Failure Handling:**
- Standard HTTP error codes (400, 401, 403, 404, 500).
- Frontend shows appropriate error states.
- Retry with exponential backoff for transient 5xx errors.
- Token refresh on 401.

**Rationale:** REST is the natural choice for CRUD operations. No real-time requirement for these interactions. JWT provides stateless auth that scales horizontally.

---

### C2: Browser ↔ LiveKit Server (Audio Transport)

**Purpose:** Real-time bidirectional audio during the interview.

| Attribute | Detail |
|---|---|
| Sender/Receiver | Browser ↔ LiveKit Server (bidirectional) |
| Protocol | WebRTC (audio), LiveKit signaling (WebSocket) |
| Sync/Async | Persistent bidirectional connection |
| Auth | LiveKit participant token (JWT, obtained from Spring Boot via C1) |

**Information Exchanged:**
- Outbound: Candidate's microphone audio stream (Opus codec).
- Inbound: AI interviewer's synthesized speech audio stream.
- Signaling: Connection negotiation, track subscription, room events.

**Failure Handling:**
- LiveKit SDK auto-reconnects on transient network failures.
- Frontend detects `disconnected` / `reconnecting` states and shows UI indicators.
- If reconnection fails after timeout → surface error, offer to rejoin.
- Interview state is preserved server-side; reconnection resumes the session.

**Rationale:** WebRTC provides sub-second audio latency — essential for natural conversation. LiveKit abstracts STUN/TURN, codec negotiation, and adaptive bitrate. We don't build raw WebRTC infrastructure.

---

### C3: Spring Boot → LiveKit Server (Room & Token Management)

**Purpose:** Create interview rooms, generate participant tokens, dispatch agents.

| Attribute | Detail |
|---|---|
| Sender | Spring Boot |
| Receiver | LiveKit Server |
| Protocol | LiveKit Server SDK (HTTP REST under the hood) |
| Sync/Async | Synchronous |
| Auth | LiveKit API key + secret |

**Information Exchanged:**
- **Create Room:** Room name (derived from interview ID), room configuration (max participants = 2, empty timeout).
- **Generate Token:** Participant identity (user ID), room name, permissions (can publish audio, can subscribe).
- **Dispatch Agent:** Room name, interview metadata (interview ID, passed as agent dispatch data).

**Failure Handling:**
- If room creation fails → return error to user, do not proceed to interview.
- If token generation fails → return error, user cannot join.
- If agent dispatch fails → Spring Boot can retry or report failure. Interview should not start without an agent present.

**Rationale:** Spring Boot is the gatekeeper. It validates the user is authenticated, the interview exists and is in the correct state, then creates the room and hands back a scoped token. The browser never talks to LiveKit's admin API directly.

> **Key Security Property:** The browser receives a token that only allows joining one specific room with limited permissions. Spring Boot controls who can join what.

---

### C4: Spring Boot ↔ Python AI Engine (Internal Service Communication)

**Purpose:** Non-real-time AI operations — interview plan generation, evaluation, report generation.

| Attribute | Detail |
|---|---|
| Sender/Receiver | Bidirectional (Spring Boot calls Python; Python calls back or pushes results) |
| Protocol | Internal HTTP/REST (JSON) |
| Sync/Async | **Mixed** — see below |
| Auth | Shared service token or mTLS (internal network) |

**Operations:**

| Operation | Direction | Sync/Async | Why |
|---|---|---|---|
| Generate interview plan | Spring Boot → Python | **Async with callback** | Plan generation involves LLM calls (2-10s). Don't block the user. |
| Get interview plan status | Spring Boot → Python | Sync | Quick status check. |
| Trigger evaluation | Python Agent → Python Engine (or Spring Boot → Python) | **Async with callback** | Evaluation involves multiple LLM calls. |
| Submit evaluation results | Python → Spring Boot | Async callback (webhook-style POST) | Push results when ready. |
| Submit transcript | Python Agent → Spring Boot | Async POST | Persist transcript chunks or final transcript. |

**Information Exchanged:**
- Interview plan request: interview ID, parsed resume data, job description, difficulty, duration.
- Interview plan response: structured plan (topics, question outlines, time allocation).
- Evaluation request: interview ID, full transcript, interview plan, difficulty.
- Evaluation response: structured scores, evidence, feedback.

**Failure Handling:**
- Timeout on plan generation → retry once, then surface error to user.
- Evaluation failure → mark interview as "evaluation_pending", retry via background job.
- Spring Boot validates callback payloads (interview ID must exist, state must be valid).
- Idempotency keys on callbacks to prevent duplicate processing.

**Rationale:** Internal HTTP keeps things simple — no message broker needed for two services. Async callbacks (Python POSTs back to Spring Boot) handle long-running AI operations without holding HTTP connections open. If we later need guaranteed delivery, we can add a lightweight queue.

> **Confirmed Decision (ADR-006):** The Python agent persists transcripts through Spring Boot's authenticated internal API using asynchronous batching. See §6 for the full transcript persistence flow.

---

### C5: Python AI Agent ↔ LiveKit (Real-Time Interview Pipeline)

**Purpose:** This is the **critical real-time path** — the heart of the product.

| Attribute | Detail |
|---|---|
| Sender/Receiver | Python Agent ↔ LiveKit Server (bidirectional) |
| Protocol | LiveKit Agent Framework (WebRTC + LiveKit SDK) |
| Sync/Async | Persistent streaming connection |
| Auth | LiveKit agent API key + secret |

**Architecture Decision: The Python AI Engine runs AS a LiveKit Agent.**

LiveKit's Agent Framework allows a Python process to:
1. Register as an agent worker.
2. Be dispatched to a room when a participant joins.
3. Receive audio tracks from participants.
4. Publish audio tracks back to participants.

This means our Python interview engine is embedded within the agent process. The real-time pipeline runs in-process, eliminating a network hop on the critical audio path.

```
┌─────────────────── PYTHON AGENT PROCESS ──────────────────────┐
│                                                                │
│  ┌──────────┐    ┌──────────────┐    ┌────────────────────┐   │
│  │ LiveKit  │    │ STT Pipeline │    │ Interview Engine   │   │
│  │ Agent SDK│───►│ (streaming)  │───►│                    │   │
│  │          │    │              │    │ • Context manager   │   │
│  │ Receives │    │ Audio chunks │    │ • Question selector │   │
│  │ audio    │    │ → text       │    │ • Follow-up logic  │   │
│  └──────────┘    └──────────────┘    │ • LLM calls        │   │
│                                      └─────────┬──────────┘   │
│  ┌──────────┐    ┌──────────────┐              │              │
│  │ LiveKit  │    │ TTS Pipeline │              │              │
│  │ Agent SDK│◄───│ (streaming)  │◄─────────────┘              │
│  │          │    │              │    Response text             │
│  │ Publishes│    │ Text → audio │                             │
│  │ audio    │    │ chunks       │                             │
│  └──────────┘    └──────────────┘                             │
│                                                                │
└────────────────────────────────────────────────────────────────┘
```

**Real-Time Pipeline (Critical Path):**

```
Candidate speaks
  │
  ▼ (WebRTC, ~50-150ms network)
LiveKit routes audio to agent
  │
  ▼ (in-process)
STT processes audio stream (streaming, ~200-500ms to partial, ~500-1500ms to final)
  │
  ▼ (in-process)
End-of-turn detection (VAD — Voice Activity Detection, ~300-800ms after silence)
  │
  ▼ (in-process)
Interview engine processes complete utterance
  │
  ▼ (in-process, LLM API call ~500-2000ms to first token)
LLM generates response text (streaming)
  │
  ▼ (in-process, as tokens arrive)
TTS converts text to audio (streaming, ~200-500ms to first audio chunk)
  │
  ▼ (in-process)
Agent publishes audio to LiveKit
  │
  ▼ (WebRTC, ~50-150ms network)
Candidate hears response
```

**Estimated End-to-End Latency (optimistic):**
- Network round-trip: ~100-300ms
- VAD + STT finalization: ~500-1500ms
- LLM to first token: ~500-2000ms
- TTS to first audio: ~200-500ms
- **Total to first audio of response: ~1.3 — 4.3 seconds**

This is the range we need to target and optimize. Under ~2 seconds feels conversational. Over ~4 seconds feels sluggish.

**Key Optimization: Streaming Pipeline**
- STT streams partial transcripts as the candidate speaks.
- As soon as end-of-turn is detected and final transcript is available, the LLM call begins.
- LLM streams tokens, and TTS begins generating audio from the first sentence/chunk before the LLM finishes.
- TTS streams audio chunks to LiveKit, which routes them to the browser.
- The candidate hears the first words of the response while the rest is still being generated.

This pipelining is critical. Without it, each step waits for the previous to fully complete, pushing latency to 5-10+ seconds.

**Failure Handling:**
- STT returns empty/low-confidence → Agent asks candidate to repeat.
- LLM timeout → Agent says "Let me think about that" (filler), retries.
- TTS failure → Fall back to alternative voice or log error, skip to next question.
- Agent crash → LiveKit detects agent departure, Spring Boot is notified via webhook, interview marked as interrupted.
- Candidate disconnects → Agent waits (configurable timeout), then gracefully ends session.

---

### C6: Python Agent → External AI Models

**Purpose:** STT, LLM, and TTS inference.

| Attribute | Detail |
|---|---|
| Sender | Python Agent |
| Receiver | External model providers (or self-hosted inference servers) |
| Protocol | HTTPS (streaming where supported) |
| Sync/Async | Streaming (SSE for LLM, chunked for TTS, WebSocket for some STT) |
| Auth | API keys per provider |

**Information Exchanged:**
- **STT:** Audio chunks → transcribed text (streaming)
- **LLM:** System prompt + conversation history + current answer → next interviewer utterance (streaming tokens)
- **TTS:** Text → audio chunks (streaming)

**Privacy Considerations:**
- Resume content and JD may be sent to LLM provider as context.
- Candidate speech audio sent to STT provider.
- Document which data flows to which provider.
- Minimize PII sent to external services where possible.

**Failure Handling:**
- Circuit breaker pattern for each provider.
- Fallback providers if primary is unavailable (design interface to support this).
- Rate limit awareness and backoff.

---

### C7: Spring Boot → PostgreSQL

**Purpose:** All persistent application data.

| Attribute | Detail |
|---|---|
| Sender | Spring Boot |
| Receiver | PostgreSQL |
| Protocol | JDBC via HikariCP connection pool |
| Sync/Async | Synchronous (within request threads) |
| Auth | Database credentials (environment config) |

**Information Exchanged:**
- User records, interview sessions, configurations, transcripts, evaluations, reports.

**Failure Handling:**
- Connection pool exhaustion → 503 to client, alert.
- Query timeout → configurable per-query type.
- Transaction rollback on failure.

---

### C8: Spring Boot → Object Storage

**Purpose:** Resume file storage and retrieval.

| Attribute | Detail |
|---|---|
| Sender | Spring Boot |
| Receiver | S3-compatible storage |
| Protocol | S3 SDK (HTTPS) |
| Sync/Async | Synchronous |
| Auth | IAM credentials or access keys |

**Information Exchanged:**
- Upload: resume file (PDF/DOCX) → storage key.
- Download: storage key → pre-signed URL (time-limited) or streamed content.

**Security:**
- Files stored with private ACL.
- Access only through pre-signed URLs generated by Spring Boot after authorization check.
- No public bucket access.

---

### C9: LiveKit → Spring Boot (Webhooks)

**Purpose:** Room and participant lifecycle events.

| Attribute | Detail |
|---|---|
| Sender | LiveKit Server |
| Receiver | Spring Boot |
| Protocol | HTTPS POST (webhooks) |
| Sync/Async | Asynchronous (event-driven) |
| Auth | Webhook secret (HMAC signature verification) |

**Events of Interest:**
- `room_started` — Room created.
- `participant_joined` — Candidate or agent joined.
- `participant_left` — Candidate or agent left.
- `room_finished` — Room closed.

**How We Use These:**
- Track interview session state (in_progress, candidate_disconnected, completed).
- Detect if the agent fails to join (timeout → alert, mark interview as failed).
- Detect candidate disconnection → start grace period, then finalize if no reconnect.
- Update interview status in PostgreSQL.

**Failure Handling:**
- Webhook delivery retries (LiveKit retries on non-2xx).
- Idempotent webhook handlers (deduplicate by event ID).
- Events may arrive out of order → use event timestamps, not arrival order.

---

## 4. Key Interview Lifecycle Flows

### Flow F1: Interview Setup

```
Browser                Spring Boot              Python AI              Object Storage
  │                        │                        │                        │
  ├─── Upload resume ─────►│                        │                        │
  │    (multipart POST)    ├─── Store file ─────────┼───────────────────────►│
  │                        │◄── Storage key ────────┼────────────────────────┤
  │                        ├─── Save metadata ──►PG │                        │
  │◄── Resume ID ──────────┤                        │                        │
  │                        │                        │                        │
  ├─── Create interview ──►│                        │                        │
  │    (JD, difficulty,    ├─── Save interview ─►PG │                        │
  │     duration, resume)  │    (status: CREATED)   │                        │
  │                        │                        │                        │
  │                        ├─── Generate plan ─────►│                        │
  │                        │    (async, interview   │                        │
  │                        │     ID + resume +      │                        │
  │◄── Interview ID ───────┤     JD + config)       │                        │
  │    (status: PREPARING) │                        │                        │
  │                        │                        ├─── LLM calls ──►Models │
  │                        │                        │◄── Plan ───────────────┤
  │                        │◄── Plan ready ─────────┤                        │
  │                        │    (callback POST)     │                        │
  │                        ├─── Update interview ►PG│                        │
  │                        │    (status: READY)     │                        │
  │                        │                        │                        │
  ├─── Poll status ───────►│                        │                        │
  │◄── status: READY ──────┤                        │                        │
```

> **Note:** The frontend polls (or we add SSE/WebSocket for push) to know when the plan is ready. For MVP, short polling (every 2-3 seconds) is acceptable. The plan generation takes ~5-15 seconds.

### Flow F2: Joining the Interview

```
Browser                Spring Boot              LiveKit              Python Agent
  │                        │                        │                     │
  ├─── Join interview ────►│                        │                     │
  │    (interview ID)      │                        │                     │
  │                        ├─── Validate ──────────►│                     │
  │                        │    (interview exists,  PG                    │
  │                        │     user owns it,      │                     │
  │                        │     status = READY)    │                     │
  │                        │                        │                     │
  │                        ├─── Create room ───────►│                     │
  │                        │    (room name =        │                     │
  │                        │     interview_{id})    │                     │
  │                        │                        │                     │
  │                        ├─── Dispatch agent ────►│                     │
  │                        │    (metadata:          │──── Dispatch ──────►│
  │                        │     interview_id)      │     agent to room   │
  │                        │                        │                     │
  │                        ├─── Generate token ────►│                     │
  │                        │    (user identity,     │                     │
  │                        │     room, permissions) │                     │
  │                        │◄── Token ──────────────┤                     │
  │                        │                        │                     │
  │                        ├─── Update status ──►PG │                     │
  │                        │    (IN_PROGRESS)       │                     │
  │◄── LiveKit token ──────┤                        │                     │
  │                        │                        │                     │
  ├─── Connect to room ───────────────────────────►│                     │
  │    (WebRTC, using      │                        │                     │
  │     LiveKit client SDK │                        │                     │
  │     + token)           │                        │                     │
  │                        │                        │◄── Agent joins ─────┤
  │◄── Audio track ◄──────────────────────────────►│◄──► Audio ──────────┤
  │    (bidirectional)     │                        │    (bidirectional)   │
```

### Flow F3: Real-Time Interview (Steady State)

```
Candidate              LiveKit              Python Agent                 Models
  │                       │                      │                         │
  ├─── Speaks ──────────►│                      │                         │
  │    (audio stream)    ├─── Route audio ─────►│                         │
  │                      │                      ├─── Stream to STT ──────►│
  │                      │                      │◄── Partial transcript ──┤
  │                      │                      │◄── Final transcript ────┤
  │                      │                      │                         │
  │                      │                      ├─── Interview engine     │
  │                      │                      │    evaluates answer,    │
  │                      │                      │    selects next action  │
  │                      │                      │                         │
  │                      │                      ├─── LLM generates ──────►│
  │                      │                      │    response (streaming) │
  │                      │                      │◄── Tokens stream back ──┤
  │                      │                      │                         │
  │                      │                      ├─── TTS converts ───────►│
  │                      │                      │    (streaming)          │
  │                      │                      │◄── Audio chunks ────────┤
  │                      │                      │                         │
  │                      │◄── Publish audio ────┤                         │
  │◄── Hear response ───┤    (streaming)       │                         │
  │                      │                      │                         │
  │                      │                      ├─── Buffer transcript    │
  │                      │                      │    for persistence      │
  │                      │                      │    (batch, not per-     │
  │                      │                      │     utterance)          │
```

### Flow F4: Interview Completion & Evaluation

```
Python Agent           Spring Boot              Python AI Engine          Models
  │                        │                        │                       │
  ├─── End interview ─────►│                        │                       │
  │    (transcript,        │                        │                       │
  │     interview_id,      │                        │                       │
  │     completion reason) │                        │                       │
  │                        ├─── Save transcript ►PG │                       │
  │                        ├─── Update status ──►PG │                       │
  │                        │    (COMPLETED)         │                       │
  │                        │                        │                       │
  │                        ├─── Trigger eval ──────►│                       │
  │                        │    (async)             │                       │
  │                        │                        ├─── LLM evaluates ───►│
  │                        │                        │    (multiple calls)   │
  │                        │                        │◄── Results ───────────┤
  │                        │                        │                       │
  │                        │◄── Eval results ───────┤                       │
  │                        │    (callback POST)     │                       │
  │                        ├─── Save evaluation ►PG │                       │
  │                        ├─── Generate report ►PG │                       │
  │                        ├─── Update status ──►PG │                       │
  │                        │    (EVALUATED)         │                       │
```

---

## 5. Interview State Machine

### 5.1 States

| State | Description | Who Triggers Entry |
|---|---|---|
| `CREATED` | Interview record saved. Resume and JD associated. | User creates interview via browser. |
| `PREPARING` | Plan generation in progress. | Spring Boot, after dispatching plan request to Python. |
| `PLAN_FAILED` | Plan generation failed after retries. | Spring Boot, on plan-generation failure callback or timeout. |
| `READY` | Plan generated. Interview is ready to start. | Spring Boot, on plan-ready callback from Python. |
| `IN_PROGRESS` | Candidate and agent are in the room. Interview is active. | Spring Boot, when both participants have joined (via webhook + join API). |
| `COMPLETED` | Interview ended normally. Transcript is persisted. | Spring Boot, on end-interview event from agent. |
| `INTERRUPTED` | Candidate disconnected and did not reconnect within the grace period. | Spring Boot, after grace-period timeout triggered by LiveKit webhook. |
| `FAILED` | Unrecoverable system error (agent crash, infrastructure failure). | Spring Boot, on agent-departure webhook with no normal completion, or on manual investigation. |
| `EVALUATING` | Evaluation in progress. | Spring Boot, after triggering evaluation on Python service. |
| `EVALUATION_FAILED` | Evaluation failed after retries. | Spring Boot, on evaluation failure callback or retry exhaustion. |
| `EVALUATED` | Evaluation complete. Report available. | Spring Boot, on evaluation-results callback from Python. |

### 5.2 Valid Transitions

```
                                  ┌──────────────┐
                       ┌─────────►│ PLAN_FAILED  │
                       │          └──────┬───────┘
                       │ (failure)       │ (retry)
                       │                 ▼
┌─────────┐     ┌──────┴─────┐     ┌──────────┐     ┌──────────────┐
│ CREATED ├────►│ PREPARING  │◄────┤          ├────►│ IN_PROGRESS  │
└─────────┘     └────────────┘     │  READY   │     └──┬───┬───┬───┘
                                   └──────────┘        │   │   │
                                                       │   │   │
                             ┌─────────────────────────┘   │   └─────────────────┐
                             │ (normal end)                 │ (disconnection)     │ (system error)
                             ▼                              ▼                     ▼
                      ┌──────────┐                   ┌──────────────┐      ┌──────────┐
                      │COMPLETED │                   │ INTERRUPTED  │      │  FAILED  │
                      └────┬─────┘                   └──────┬───────┘      └──────────┘
                           │                                │
                           │ (trigger eval)                 │ (trigger partial eval)
                           ▼                                ▼
                      ┌──────────────┐◄─────────────────────┘
                      │ EVALUATING   │
                      └──┬───────┬───┘
                         │       │
              (success)  │       │ (failure)
                         ▼       ▼
                  ┌──────────┐  ┌───────────────────┐
                  │EVALUATED │  │ EVALUATION_FAILED │
                  └──────────┘  └─────────┬─────────┘
                                          │ (retry)
                                          ▼
                                   ┌──────────────┐
                                   │ EVALUATING   │
                                   └──────────────┘
```

### 5.3 Transition Rules

| From | To | Trigger | Validation | Side Effects |
|---|---|---|---|---|
| `CREATED` | `PREPARING` | Spring Boot dispatches plan request | Interview exists, user owns it | Send plan request to Python |
| `PREPARING` | `READY` | Python callback: plan ready | Interview in PREPARING, plan payload valid | Store plan in PG |
| `PREPARING` | `PLAN_FAILED` | Python callback: plan failed, or timeout (60s) | Interview in PREPARING | Record failure reason |
| `PLAN_FAILED` | `PREPARING` | User retries plan generation | Interview in PLAN_FAILED, retry count < 3 | Re-dispatch plan request |
| `READY` | `IN_PROGRESS` | Join-interview API + agent confirmed in room | Interview in READY, user owns it | Create room, dispatch agent, issue token |
| `IN_PROGRESS` | `COMPLETED` | Agent reports normal end | Interview in IN_PROGRESS, final transcript received | Persist final transcript, close room |
| `IN_PROGRESS` | `INTERRUPTED` | Candidate disconnected, grace period (120s) expired without reconnect | Interview in IN_PROGRESS | Persist buffered transcript, close room |
| `IN_PROGRESS` | `FAILED` | Agent crashed (webhook: agent left without completion event) | Interview in IN_PROGRESS | Persist buffered transcript, alert ops |
| `COMPLETED` | `EVALUATING` | Spring Boot triggers evaluation | Interview in COMPLETED, transcript exists | Send eval request to Python |
| `INTERRUPTED` | `EVALUATING` | Spring Boot triggers partial evaluation | Interview in INTERRUPTED, partial transcript exists | Send eval request with partial flag |
| `EVALUATING` | `EVALUATED` | Python callback: evaluation complete | Interview in EVALUATING, results valid | Store evaluation, generate report |
| `EVALUATING` | `EVALUATION_FAILED` | Python callback: eval failed, or retry limit reached | Interview in EVALUATING | Record failure reason |
| `EVALUATION_FAILED` | `EVALUATING` | Manual or automatic retry | Retry count < 3 | Re-dispatch eval request |

### 5.4 Concurrency Protection

- Each interview row has a `version` column (integer, starts at 0).
- Every state transition uses **optimistic locking**: `UPDATE interviews SET status = :new, version = version + 1 WHERE id = :id AND status = :old AND version = :expected_version`.
- If the update affects 0 rows → the transition was preempted by a concurrent actor → reject with a conflict error.
- This prevents race conditions between LiveKit webhooks, agent callbacks, and user actions arriving simultaneously.

### 5.5 Recovery Rules

| Scenario | Detection | Recovery |
|---|---|---|
| Plan generation hangs | No callback within 60s | Timeout → transition to PLAN_FAILED. User can retry. |
| Agent never joins room | Agent not in room 30s after dispatch | Close room, transition to FAILED, notify user. |
| Candidate reconnects during grace period | LiveKit `participant_joined` webhook | Cancel interruption timer, resume IN_PROGRESS. No state change needed (still IN_PROGRESS). |
| Agent crash mid-interview | LiveKit `participant_left` webhook for agent without prior completion event | Persist buffered transcript (agent's last flush), transition to FAILED. |
| Evaluation hangs | No callback within 120s | Timeout → transition to EVALUATION_FAILED. Automatic retry (up to 3 attempts), then manual investigation. |
| Spring Boot restarts during interview | Interview stuck in IN_PROGRESS with no active room | Background reconciliation job: query LiveKit for active rooms, match against IN_PROGRESS interviews, transition stale ones to FAILED. |

### 5.6 Terminal States and User Actions

| Terminal State | User Can... |
|---|---|
| `EVALUATED` | View report, download PDF, view in history. |
| `FAILED` | See failure reason. Start a new interview (same config, new session). |
| `PLAN_FAILED` | Retry plan generation (up to 3 times). Start over with new config. |
| `EVALUATION_FAILED` | Wait for automatic retry. Contact support if retries exhausted. |

---

## 6. Transcript Persistence Flow

### 6.1 Design Principles

1. **Never block the real-time audio path.** Transcript writes happen asynchronously in a background task.
2. **Batch writes.** Individual utterances are buffered and flushed in batches to reduce HTTP overhead.
3. **Retry on failure.** If Spring Boot is temporarily unreachable, the buffer retains entries and retries.
4. **Idempotent writes.** Each transcript entry has a sequence number. Spring Boot upserts by `(interview_id, sequence_number)`, so duplicate submissions are harmless.
5. **Guaranteed final delivery.** On interview end, the agent performs a confirmed final flush before exiting.

### 6.2 Agent-Side: TranscriptBuffer

```
┌──────────────────── PYTHON AGENT PROCESS ────────────────────────┐
│                                                                   │
│  ┌─────────────────────────────────────────────────────────────┐  │
│  │  Interview Engine (real-time path)                          │  │
│  │                                                             │  │
│  │  On each turn (candidate answer or interviewer question):   │  │
│  │    entry = TranscriptEntry(                                 │  │
│  │      sequence_number = next_seq(),                          │  │
│  │      speaker = CANDIDATE | INTERVIEWER,                     │  │
│  │      text = "...",                                          │  │
│  │      timestamp = now(),                                     │  │
│  │      stt_confidence = 0.92,  # candidate entries only       │  │
│  │      question_id = "q-003", # if linked to a planned Q     │  │
│  │    )                                                        │  │
│  │    buffer.append(entry)  ← non-blocking, in-memory          │  │
│  └─────────────────────────────────────────────────────────────┘  │
│                                                                   │
│  ┌─────────────────────────────────────────────────────────────┐  │
│  │  TranscriptBuffer (background async task)                   │  │
│  │                                                             │  │
│  │  buffer: List[TranscriptEntry]                              │  │
│  │  max_buffer_size: 200 entries                               │  │
│  │  flush_interval: 10 seconds                                 │  │
│  │  flush_threshold: 20 entries                                │  │
│  │  last_confirmed_seq: -1                                     │  │
│  │                                                             │  │
│  │  Flush triggers (whichever comes first):                    │  │
│  │    • Timer: every flush_interval seconds                    │  │
│  │    • Threshold: buffer reaches flush_threshold entries      │  │
│  │    • Interview end: forced final flush                      │  │
│  │                                                             │  │
│  │  On flush:                                                  │  │
│  │    POST /internal/interviews/{id}/transcript-batch          │  │
│  │      Body: { entries: [...], idempotency_key: "..." }       │  │
│  │      Auth: service token                                    │  │
│  │                                                             │  │
│  │  On success (HTTP 200):                                     │  │
│  │    response: { persisted_through_seq: N }                   │  │
│  │    Remove entries with seq ≤ N from buffer                  │  │
│  │    Update last_confirmed_seq = N                            │  │
│  │                                                             │  │
│  │  On failure (HTTP 5xx, timeout, connection error):          │  │
│  │    Keep entries in buffer                                   │  │
│  │    Retry with exponential backoff: 1s, 2s, 4s, 8s, 16s     │  │
│  │    Max 5 retries per flush attempt                          │  │
│  │    Log warning on each retry                                │  │
│  │                                                             │  │
│  │  Buffer overflow (> max_buffer_size):                       │  │
│  │    Log error: "Transcript buffer overflow"                  │  │
│  │    Continue interview (don't crash)                         │  │
│  │    Oldest unconfirmed entries may be lost                   │  │
│  │    Flag interview for transcript review                     │  │
│  └─────────────────────────────────────────────────────────────┘  │
└───────────────────────────────────────────────────────────────────┘
```

### 6.3 Spring Boot Side: Batch Endpoint

```
POST /internal/interviews/{id}/transcript-batch
Authorization: Bearer <service-token>

Request Body:
{
  "entries": [
    {
      "sequence_number": 14,
      "speaker": "CANDIDATE",
      "text": "I used a factory pattern because...",
      "timestamp": "2026-10-29T22:30:15.123Z",
      "stt_confidence": 0.94,
      "question_id": "q-003"
    },
    {
      "sequence_number": 15,
      "speaker": "INTERVIEWER",
      "text": "Can you explain why you chose that over...",
      "timestamp": "2026-10-29T22:30:22.456Z",
      "stt_confidence": null,
      "question_id": "q-003"
    }
  ]
}

Response (200 OK):
{
  "persisted_through_seq": 15,
  "interview_status": "IN_PROGRESS"
}
```

**Spring Boot processing:**
1. Validate service token.
2. Validate interview exists and is in `IN_PROGRESS`, `COMPLETED`, or `INTERRUPTED` state.
3. For each entry: `INSERT INTO transcript_entries (...) ON CONFLICT (interview_id, sequence_number) DO NOTHING`.
4. Return the highest persisted sequence number.
5. If interview is not in an acceptable state → return 409 Conflict with current status.

### 6.4 Final Flush on Interview End

```
Interview ends (time expired, candidate ended, or agent completed)
  │
  ▼
Agent sends end-interview event to Spring Boot
  │  POST /internal/interviews/{id}/end
  │  Body: { reason: "TIME_EXPIRED", final_seq: 42 }
  │
  ├─── Spring Boot transitions to COMPLETED (or INTERRUPTED)
  │
  ▼
Agent performs final transcript flush
  │  POST /internal/interviews/{id}/transcript-batch
  │  (all remaining buffered entries)
  │
  ├── Success? ──► Agent confirms: all entries through seq 42 persisted
  │                Agent process can exit cleanly
  │
  └── Failure? ──► Retry up to 5 times with backoff
                   │
                   ├── Eventually succeeds? ──► Clean exit
                   │
                   └── All retries exhausted? ──► Log critical error
                                                  Spring Boot marks transcript as PARTIAL
                                                  Agent exits (entries are lost)
                                                  Ops alert triggered
```

### 6.5 Transcript Completeness Tracking

Each interview record includes:

| Field | Purpose |
|---|---|
| `transcript_status` | `STREAMING`, `COMPLETE`, `PARTIAL` |
| `expected_final_seq` | Set by agent on interview end. Allows Spring Boot to verify all entries arrived. |
| `persisted_through_seq` | Highest confirmed sequence number in DB. |

**Verification:** After the final flush, Spring Boot compares `expected_final_seq` with `persisted_through_seq`. If they match → `COMPLETE`. If not → `PARTIAL` (some entries were lost between the agent's last successful flush and the end of the interview).

Reports generated from `PARTIAL` transcripts should be flagged: "This evaluation is based on a partial transcript."

---

## 7. Resolved Architecture Questions

| # | Question | Decision | ADR |
|---|----------|----------|-----|
| Q1 | Should the Python agent persist transcripts directly to PG or through Spring Boot? | **Through Spring Boot** — async batched writes via internal API | ADR-006 |
| Q2 | How does the frontend know when plan generation is complete? | **Short polling for MVP** (every 2-3s), upgrade to SSE later if needed | — |
| Q3 | Should the agent load the interview plan from Spring Boot or directly from PG? | **From Spring Boot API** — agent calls GET /internal/interviews/{id}/plan | ADR-006 |
| Q4 | How does the agent get resume text? | **Spring Boot provides parsed resume text in plan generation request to Python AI Engine** | — |
| Q5 | Do we need Redis for anything in MVP? | **No** — JWT is stateless, interview state in PG, rate limiting starts in-memory | — |
| Q6 | Do we need a message broker? | **No** — async HTTP callbacks between 2 services are sufficient | — |

## 8. Remaining Open Questions

| # | Question | Impact | Status |
|---|----------|--------|--------|
| Q7 | LiveKit self-hosted vs. LiveKit Cloud? | Cost, ops, data privacy | **Start with Cloud for dev.** Production decision deferred. |
| Q8 | STT/TTS/LLM provider selection | Latency, cost, quality | Not started — next design task after state machine confirmation. |
| Q9 | How should INTERRUPTED interviews surface in the user's history? | UX | Undecided — design during UI/UX step. |
| Q10 | Should PARTIAL transcript evaluations be shown to users or hidden? | Product decision | Recommendation: show with clear flag. Decide during evaluation design. |

---

## 7. Security Summary for Communication Paths

| Path | Auth Mechanism | Why |
|---|---|---|
| Browser → Spring Boot | JWT (issued at login) | Stateless, scales horizontally |
| Browser → LiveKit | Scoped participant token (JWT) | Time-limited, room-specific, minimal permissions |
| Spring Boot → LiveKit | API key + secret | Server-to-server, never exposed to browser |
| Spring Boot → Python | Service token or mTLS | Internal network, mutual authentication |
| Python → Spring Boot | Same service token | Callback authentication |
| LiveKit → Spring Boot | Webhook HMAC signature | Verify event authenticity |
| Python → Models | Provider API keys | Per-provider, rotatable |
| Spring Boot → PG | DB credentials | Connection pool, env config |
| Spring Boot → S3 | IAM / access keys | Scoped permissions |

---

## 8. What This Architecture Does NOT Include (Intentionally)

- **No Kubernetes** — deployment topology TBD after workload characterization.
- **No message broker** — HTTP callbacks sufficient for 2-service communication.
- **No Redis** — not yet justified for MVP.
- **No WebSocket from browser to Spring Boot** — REST + polling sufficient for MVP; LiveKit handles real-time.
- **No separate microservices** — modular monolith with one separate AI service.
- **No CDN** — no static asset optimization needed yet.
- **No API gateway** — Spring Boot handles routing, auth, and rate limiting directly.
