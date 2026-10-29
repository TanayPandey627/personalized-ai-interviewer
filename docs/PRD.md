# Product Requirements Document — AI Interviewer SaaS

**Status:** COMPLETE (Step 1 of 7)
**Last Updated:** 2026-10-29

---

## 1. Product Overview

An AI-powered technical interview simulation platform. Candidates upload a resume, provide a job description, configure an interview, and participate in a realistic voice-based interview with an AI interviewer.

The AI asks questions relevant to the candidate's profile, conducts technical and project-based interviews, asks follow-up and cross-questions, adapts to the candidate's responses, and generates actionable feedback.

## 2. Target Users

- Freshers preparing for software engineering interviews.
- Experienced developers preparing for job changes.
- Candidates targeting interviews for a specific job description.

## 3. Scale Target

- Design for **1,000 concurrent users**.
- Initial expected usage: ~100 concurrent users.
- Validate capacity through load testing.

## 4. Interview Mode

- **MVP: Voice-only.** Video excluded.
- Candidate interacts via microphone and speakers.
- Natural-sounding interviewer speech with conversational turn-taking.

---

## 5. User Authentication

- Email/password registration and login.
- Google Sign-In.
- Secure session management.
- User-specific interview history and reports.
- Strict data isolation between users.

## 6. Interview Configuration

Before starting, users can:
1. Upload a resume.
2. Provide a job description.
3. Select interview difficulty.
4. Select interview duration.
5. Start the interview.

> **Open question:** Whether users should have a persistent multi-resume library is undecided for MVP.

## 7. Interview Types (MVP)

### A. Technical Interviews
Questions covering programming fundamentals, OOP, DSA, databases, OS/networks, and technologies relevant to the job. Questions selected per candidate profile and role.

### B. Project-Based Interviews
AI identifies resume projects and probes architecture, implementation, technical decisions, trade-offs, and genuine understanding.

> HR and behavioral interviews are outside MVP scope.

## 8. Question Generation Strategy

### Pre-Interview
Extract resume info → analyze JD → identify skills/projects → generate interview plan → prepare questions matched to difficulty and duration.

### During Interview
Ask one question at a time → receive answer → interpret in context → decide follow-up or next topic → maintain context → avoid repetition → maintain difficulty level.

The plan provides structure; the engine adapts to answers.

## 9. Voice Interaction

Pipeline: Candidate speaks → audio transport → speech recognition → interview orchestration → response generation → speech generation → audio delivery.

Requirements:
- Natural speech, low latency.
- STT and TTS.
- Turn detection, pause handling.
- Graceful mic permission and recognition error handling.
- Ability to repeat questions.
- Unclear answers → request clarification, never penalize for STT failure.

## 10. Interview Controls (MVP)

- Start interview.
- End interview.
- No pause/resume/skip.
- Backend must handle disconnections and failures safely.

## 11. Evaluation

Report includes:
- Overall score, technical knowledge, problem-solving, project depth, communication clarity.
- Strengths, weaknesses, improvement suggestions.
- Evidence from candidate answers.
- Pass/fail assessment.

Must distinguish: correct, partially correct, incorrect, unanswered, and untranscribable answers.

## 12. Data Retention

Store: metadata, questions, text transcripts, dates, difficulty, status, evaluations, reports.

**Audio recordings must not be stored.**

Transcripts and reports are personal data — protect accordingly.

## 13. Reports

Users can view scores, evaluations, strengths/weaknesses, evidence, and download PDF.
Reports generated only after proper interview completion.

---

## Decisions Log

| Decision | Status |
|---|---|
| Voice-only MVP | ✅ Confirmed |
| Technical + Project-based interviews | ✅ Confirmed |
| No HR/behavioral interviews in MVP | ✅ Confirmed |
| No pause/resume/skip controls in MVP | ✅ Confirmed |
| No audio recording storage | ✅ Confirmed |
| Multi-resume library | ❓ Undecided |
| Email/password + Google auth | ✅ Confirmed |
| PDF report download | ✅ Confirmed |
