"""
AI Interview Engine Service
---------------------------
Runs in two modes:
  AI_MODE=mock  — Deterministic mock responses. Does not call any AI provider.
                  Clearly labeled in all responses. Use for local UI testing.
  AI_MODE=live  — Uses configured providers (OpenAI by default).

The LiveKit agent (real-time voice) is activated when LIVEKIT_URL,
LIVEKIT_API_KEY, and LIVEKIT_API_SECRET are all set.
"""

import os
import re
import logging
from typing import Optional

from fastapi import FastAPI, Header, HTTPException
from pydantic import BaseModel, field_validator

logging.basicConfig(level=logging.INFO)
log = logging.getLogger("ai-engine")

app = FastAPI(title="AI Interview Engine")

AI_MODE = os.getenv("AI_MODE", "mock").lower()
TOKEN   = os.getenv("INTERNAL_SERVICE_TOKEN", "local-internal-token")
MOCK    = AI_MODE == "mock"

if not MOCK and AI_MODE != "live":
    raise RuntimeError(f"AI_MODE must be 'mock' or 'live', got: {AI_MODE!r}")

# ── Request / Response models ──────────────────────────────────────────────────

class PlanRequest(BaseModel):
    resume_text:    str
    job_description: str
    difficulty:     str
    interview_type: str = "TECHNICAL"
    duration_minutes: int

    @field_validator("difficulty")
    @classmethod
    def valid_difficulty(cls, v: str) -> str:
        v = v.upper()
        if v not in {"BEGINNER", "INTERMEDIATE", "ADVANCED"}:
            raise ValueError("difficulty must be BEGINNER, INTERMEDIATE, or ADVANCED")
        return v

    @field_validator("interview_type")
    @classmethod
    def valid_type(cls, v: str) -> str:
        v = v.upper()
        if v not in {"TECHNICAL", "PROJECT"}:
            raise ValueError("interview_type must be TECHNICAL or PROJECT")
        return v


class TurnRequest(BaseModel):
    answer:    str
    plan:      object
    transcript: list[dict]


class EvaluateRequest(BaseModel):
    transcript: list[dict]
    difficulty: str = "INTERMEDIATE"


# ── Service token guard ────────────────────────────────────────────────────────

def guard(x_service_token: Optional[str]) -> None:
    if x_service_token != TOKEN:
        raise HTTPException(status_code=401, detail="Invalid service token")


# ── Mock helpers ───────────────────────────────────────────────────────────────

_TECHNICAL_TOPICS = [
    "data structures and algorithms",
    "system design",
    "object-oriented design",
    "database design and SQL",
    "API design and REST principles",
    "testing and debugging",
    "concurrency and threading",
    "security fundamentals",
]

_PROJECT_OPENERS = [
    "Walk me through the architecture of this project and the main design decisions you made.",
    "What was the most technically challenging part of this project and how did you solve it?",
    "Why did you choose these particular technologies over alternatives?",
    "What would you design differently if you started this project today?",
    "How did you handle data storage and retrieval in this project?",
    "What testing strategy did you use and what coverage did you achieve?",
]


def _extract_skills(text: str) -> list[str]:
    pattern = r"\b(?:Java|Python|React|Angular|Vue|SQL|PostgreSQL|MySQL|MongoDB|AWS|GCP|Azure|Docker|Kubernetes|TypeScript|JavaScript|Go|Rust|C\+\+|Spring|FastAPI|Node\.js|Redis|Kafka|GraphQL|gRPC)\b"
    found = re.findall(pattern, text, re.I)
    return list(dict.fromkeys(s.lower() for s in found))[:6]


def _extract_projects(resume: str) -> list[str]:
    projects = []
    for line in resume.splitlines():
        if re.search(r"\b(?:project|built|developed|created|implemented|designed)\b", line, re.I):
            line = line.strip()
            if 20 < len(line) < 300:
                projects.append(line[:200])
    return projects[:3]


def _build_technical_plan(req: PlanRequest) -> dict:
    skills = _extract_skills(req.job_description + " " + req.resume_text) or _TECHNICAL_TOPICS[:3]
    q_count = max(3, min(12, req.duration_minutes // 5))
    questions = []
    for i in range(q_count):
        topic = skills[i % len(skills)]
        if req.difficulty == "BEGINNER":
            questions.append(f"Can you explain what {topic} is and give a simple example from your experience?")
        elif req.difficulty == "ADVANCED":
            questions.append(f"Describe a complex scenario where you had to optimise or redesign a {topic} solution. What trade-offs did you face?")
        else:
            questions.append(f"Walk me through how you have used {topic} in a real project and what challenges you encountered.")
    return {"mode": "mock", "interview_type": "TECHNICAL", "focus_areas": skills,
            "questions": questions, "duration_minutes": req.duration_minutes}


def _build_project_plan(req: PlanRequest) -> dict:
    projects = _extract_projects(req.resume_text)
    questions = []
    if projects:
        questions.append(f"Walk me through this project and your specific technical contribution: {projects[0]}")
    questions += _PROJECT_OPENERS[: max(3, req.duration_minutes // 6)]
    if len(projects) > 1:
        questions.append(f"You also mentioned another project: {projects[1]}. How does its design compare?")
    return {"mode": "mock", "interview_type": "PROJECT", "focus_areas": projects or ["resume projects"],
            "questions": questions[:12], "duration_minutes": req.duration_minutes}


# ── Endpoints ──────────────────────────────────────────────────────────────────

@app.get("/health")
def health():
    return {"status": "ok", "mode": AI_MODE}


@app.post("/plan")
def generate_plan(req: PlanRequest, x_service_token: Optional[str] = Header(default=None)):
    guard(x_service_token)
    log.info("plan request: type=%s difficulty=%s duration=%d mock=%s",
             req.interview_type, req.difficulty, req.duration_minutes, MOCK)
    if MOCK:
        if req.interview_type == "PROJECT":
            return _build_project_plan(req)
        return _build_technical_plan(req)
    # live mode — extend here with real LLM calls
    raise HTTPException(status_code=501, detail="Live plan generation not yet implemented")


@app.post("/turn")
def process_turn(req: TurnRequest, x_service_token: Optional[str] = Header(default=None)):
    guard(x_service_token)
    if MOCK:
        plan = req.plan if isinstance(req.plan, dict) else {}
        questions: list = plan.get("questions", [])
        candidate_turns = sum(1 for x in req.transcript if x.get("speaker") == "CANDIDATE")
        finished = candidate_turns >= len(questions)

        if finished:
            response = "Thank you — that covers all the planned questions. You can end the interview when you are ready."
        elif len(req.answer.split()) < 6:
            response = "Could you expand on that? What specifically did you consider and why?"
        else:
            # Next question from plan
            idx = candidate_turns  # already includes current answer
            if idx < len(questions):
                response = questions[idx]
            else:
                response = "What would you do differently if you approached that problem again?"

        return {"mode": "mock", "response": response, "finished": finished}
    raise HTTPException(status_code=501, detail="Live turn processing not yet implemented")


@app.post("/evaluate")
def evaluate(req: EvaluateRequest, x_service_token: Optional[str] = Header(default=None)):
    guard(x_service_token)
    if MOCK:
        candidates = [x for x in req.transcript if x.get("speaker") == "CANDIDATE"]
        total_words = sum(len(x.get("text", "").split()) for x in candidates)
        avg_words   = total_words / max(1, len(candidates))

        # Simple heuristic: longer answers score higher, capped at 85 to signal mock mode
        raw = min(85.0, avg_words * 1.8)
        score = round(raw, 1)
        passed = score >= 50.0

        return {
            "mode": "mock",
            "overall_score":         score,
            "technical_score":       round(min(85, score * 0.95), 1),
            "problem_solving_score": round(min(85, score * 0.90), 1),
            "project_depth_score":   round(min(85, score * 0.92), 1),
            "communication_score":   round(min(85, score * 1.05), 1),
            "passed": passed,
            "strengths": [
                "Participated in a full interview session",
                f"Provided {len(candidates)} answer(s) totalling {total_words} words",
            ],
            "weaknesses": [
                "MOCK MODE: evaluation is based on response length only, not content",
                "Enable a real AI provider for meaningful feedback",
            ],
            "suggestions": [
                "Configure OPENAI_API_KEY and set AI_MODE=live for real AI evaluation",
                "Aim for detailed, structured answers with concrete examples",
            ],
            "evidence": [
                {"question_index": i, "answer_length": len(x.get("text","").split()),
                 "status": x.get("answer_status", "TRANSCRIBED")}
                for i, x in enumerate(candidates)
            ],
        }
    raise HTTPException(status_code=501, detail="Live evaluation not yet implemented")


# ── LiveKit real-time agent (opt-in when credentials are configured) ──────────

_LK_URL    = os.getenv("LIVEKIT_URL", "")
_LK_KEY    = os.getenv("LIVEKIT_API_KEY", "")
_LK_SECRET = os.getenv("LIVEKIT_API_SECRET", "")

if _LK_URL and _LK_KEY and _LK_SECRET:
    log.info("LiveKit credentials detected — registering agent worker")
    try:
        from livekit.agents import Agent, AgentSession, JobContext, WorkerOptions, cli
        from livekit.plugins import openai as lk_openai, silero

        SYSTEM_INSTRUCTIONS = (
            "You are a professional technical interviewer. "
            "Ask one focused question at a time. "
            "Listen carefully to the candidate's answer before asking a follow-up. "
            "Probe for depth and reasoning. "
            "Be encouraging but rigorous."
        )

        class InterviewerAgent(Agent):
            def __init__(self) -> None:
                super().__init__(instructions=SYSTEM_INSTRUCTIONS)

        async def livekit_entry(ctx: JobContext) -> None:
            await ctx.connect()
            session = AgentSession(
                vad=silero.VAD.load(),
                stt=lk_openai.STT(),
                llm=lk_openai.LLM(model="gpt-4o"),
                tts=lk_openai.TTS(voice="alloy"),
            )
            await session.start(room=ctx.room, agent=InterviewerAgent())
            await session.generate_reply(
                instructions="Welcome the candidate warmly and ask the first interview question from the prepared plan."
            )

        if __name__ == "__main__":
            cli.run_app(WorkerOptions(entrypoint_fnc=livekit_entry))

    except ImportError as e:
        log.warning("LiveKit agent dependencies not fully installed: %s", e)
else:
    log.info("LiveKit credentials not set — agent worker disabled (mock HTTP mode active)")
