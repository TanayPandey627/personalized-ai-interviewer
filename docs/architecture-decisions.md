# Architecture Decision Records

**Last Updated:** 2026-10-29

---

## ADR-005: Python AI Engine Embedded in LiveKit Agent

**Status:** Confirmed
**Date:** 2026-10-29

**Context:** The real-time voice pipeline requires the lowest possible latency between receiving candidate audio, running the interview engine, and producing the interviewer's response. We have a separate Python AI engine and a LiveKit-based audio transport layer. We need to decide how they relate at the process level.

**Decision:** The Python interview engine runs in-process within the LiveKit agent. The interview engine is structured as a set of independent Python modules (context manager, question selector, follow-up logic, evaluator) that the agent imports. The engine's non-real-time capabilities (plan generation, evaluation) are also exposed as an HTTP API that Spring Boot can call.

**Rationale:**
- Eliminates a network hop on the critical real-time audio path (STT → engine → TTS all in-process).
- LiveKit's agent framework is Python-native, so no language bridge is needed.
- Internal module boundaries (not process boundaries) provide clean separation without latency cost.
- The HTTP API surface for non-real-time operations preserves independent deployability for those workloads.

**Extraction Path:** If scaling demands it, the interview engine modules can be extracted behind an internal gRPC/HTTP interface. The agent would then become a thin audio-I/O layer. This is a deployment change, not a rewrite, because the engine's interface is already a set of Python function calls with defined inputs and outputs.

**Consequences:**
- Agent process has higher memory footprint (engine state + audio buffers + model client state).
- Must monitor per-agent resource consumption and set concurrency limits per worker.
- Engine code must not block the asyncio event loop (all LLM/STT/TTS calls must be async).

---

## ADR-006: Spring Boot as Sole PostgreSQL Gateway

**Status:** Confirmed
**Date:** 2026-10-29

**Context:** Both Spring Boot and the Python agent produce data that must be persisted (interview records, transcripts, evaluations). We need to decide whether the Python agent writes directly to PostgreSQL or routes through Spring Boot.

**Decision:** All database writes go through Spring Boot's authenticated internal API. The Python agent does not have direct PostgreSQL credentials.

**Rationale:**
- Centralizes authorization and data validation in one service.
- Reduces the number of components with database credentials (smaller attack surface).
- Spring Boot owns the interview state machine — routing all writes through it ensures state transition integrity.
- The latency penalty is acceptable because transcript persistence is not on the real-time audio path (buffered and batched asynchronously).

**Consequences:**
- The Python agent must implement an asynchronous transcript buffer with batching, retries, and idempotency.
- Spring Boot must expose internal endpoints for transcript batch submission, evaluation results, and interview events.
- If Spring Boot is temporarily unreachable, the agent buffers locally and retries. A maximum buffer size and graceful degradation policy are required.
- Final transcript delivery on interview end must be confirmed before the agent process exits.

---

## ADR-007: Interview State Machine Owned by Spring Boot

**Status:** Confirmed
**Date:** 2026-10-29

**Context:** Interview state (CREATED, IN_PROGRESS, COMPLETED, etc.) must be consistent across all components. Multiple actors can trigger transitions: the user (via browser), the Python agent, LiveKit webhooks, and background evaluation jobs.

**Decision:** Spring Boot is the single authority for interview state transitions. All other components report events; Spring Boot validates and executes transitions.

**States:** CREATED → PREPARING → READY → IN_PROGRESS → COMPLETED → EVALUATING → EVALUATED, plus PLAN_FAILED, INTERRUPTED, FAILED, EVALUATION_FAILED.

**Rationale:**
- A single transition authority prevents race conditions and split-brain states.
- Database-level locking (optimistic locking with a version column) ensures concurrent transition attempts are serialized.
- The state machine is the backbone of interview lifecycle reliability — it must be in the component we control most directly.

**Consequences:**
- Every state transition request must be validated against the set of legal transitions.
- The Python agent cannot assume a transition succeeded — it must handle rejection.
- LiveKit webhook handlers must be idempotent and tolerate out-of-order delivery.
- Recovery rules and retry policies must be defined for each terminal/error state.

See architecture.md §5 for the full state machine diagram and transition rules.

---

## ADR-001: Modular Monolith + Separate AI Service

**Status:** Confirmed
**Date:** 2026-10-29

**Context:** We need an architecture that supports the MVP without unnecessary infrastructure, but can evolve toward 1,000 concurrent users.

**Decision:** Modular monolith (Spring Boot) for application logic + separate Python service for AI orchestration.

**Rationale:**
- Avoids premature microservice complexity.
- Clear module boundaries enable future extraction.
- AI service has fundamentally different resource needs (GPU, long-running inference) — justifies separate deployment.
- Reduces operational overhead during early development.

**Consequences:**
- Must enforce clean module boundaries within Spring Boot.
- Must define explicit interfaces between Java and Python services.
- Scaling dimensions differ per component.

---

## ADR-002: Technology Stack

**Status:** Confirmed
**Date:** 2026-10-29

| Component | Technology | Status |
|---|---|---|
| Frontend | React + TypeScript + Vite | ✅ Confirmed |
| Main Backend | Java + Spring Boot | ✅ Confirmed |
| AI Engine | Python | ✅ Confirmed |
| Real-Time Audio | WebRTC + LiveKit | ✅ Confirmed (architectural level) |
| Database | PostgreSQL | ✅ Confirmed |
| Object Storage | S3-compatible | ✅ Proposed, provider undecided |
| Cache/Coordination | Redis | ✅ Proposed, use cases to be validated |
| Containerization | Docker + Docker Compose | ✅ Confirmed for dev |
| CI/CD | GitHub Actions | ✅ Proposed |
| Observability | OpenTelemetry | ✅ Proposed |

---

## ADR-003: AI Model Strategy

**Status:** Open — specific providers undecided
**Date:** 2026-10-29

**Decision:** Hybrid architecture with replaceable model integrations behind clean interfaces.

**Open Questions:**
- Streaming STT provider
- LLM provider for interview orchestration
- Streaming TTS provider
- Self-hosted vs. external vs. hybrid
- GPU/memory requirements
- Cost per interview

**Evaluation Criteria:** Latency, accuracy, voice quality, conversational reliability, cost, operational complexity, privacy.

---

## ADR-004: No Kubernetes Initially

**Status:** Confirmed
**Date:** 2026-10-29

**Decision:** Do not introduce Kubernetes before understanding deployment topology and operational requirements.

**Rationale:** K8s adds significant operational complexity. We need to understand workload characteristics first.

---

## Pending Decisions

| Topic | Status | Notes |
|---|---|---|
| Communication flow between all components | ✅ Confirmed | ADR-005, ADR-006, ADR-007 |
| State machine transitions & recovery rules | 🔄 In Progress | Under review |
| Transcript persistence flow | 🔄 In Progress | Under review |
| Voice pipeline architecture | ❓ Not started | Next after state machine confirmation |
| STT/TTS/LLM providers | ❓ Not started | |
| LiveKit self-hosted vs. cloud | ❓ Not started | |
| Database schema | ❓ Not started | Step 3 |
| API contracts | ❓ Not started | Step 4 |
| Cloud provider | ❓ Not started | |
| Redis necessity | ❓ Not started | |
| Multi-resume library | ❓ Not started | |
| Message broker necessity | ❓ Not started | |
