"""Tests for the AI engine mock mode."""

import os
import pytest

os.environ["INTERNAL_SERVICE_TOKEN"] = "test-token"
os.environ["AI_MODE"] = "mock"

from fastapi.testclient import TestClient
from app import app

client = TestClient(app)
HEADERS = {"X-Service-Token": "test-token"}


def test_health():
    r = client.get("/health")
    assert r.status_code == 200
    assert r.json()["status"] == "ok"
    assert r.json()["mode"] == "mock"


def test_plan_technical():
    r = client.post("/plan", headers=HEADERS, json={
        "resume_text": "Developed a React application using Python and PostgreSQL",
        "job_description": "Looking for a Java Spring Boot developer with SQL experience",
        "difficulty": "INTERMEDIATE",
        "interview_type": "TECHNICAL",
        "duration_minutes": 30,
    })
    assert r.status_code == 200
    data = r.json()
    assert data["mode"] == "mock"
    assert len(data["questions"]) >= 3
    assert data["interview_type"] == "TECHNICAL"


def test_plan_project():
    r = client.post("/plan", headers=HEADERS, json={
        "resume_text": "Built a distributed inventory system. Developed a real-time dashboard project.",
        "job_description": "Backend developer role",
        "difficulty": "ADVANCED",
        "interview_type": "PROJECT",
        "duration_minutes": 45,
    })
    assert r.status_code == 200
    data = r.json()
    assert data["interview_type"] == "PROJECT"
    # First question should reference the project
    assert len(data["questions"]) > 0


def test_plan_requires_service_token():
    r = client.post("/plan", json={
        "resume_text": "x", "job_description": "y",
        "difficulty": "BEGINNER", "interview_type": "TECHNICAL", "duration_minutes": 15,
    })
    assert r.status_code == 401


def test_plan_invalid_difficulty():
    r = client.post("/plan", headers=HEADERS, json={
        "resume_text": "x", "job_description": "y",
        "difficulty": "EXPERT",  # invalid
        "interview_type": "TECHNICAL", "duration_minutes": 15,
    })
    assert r.status_code == 422


def test_turn_next_question():
    plan = {
        "mode": "mock",
        "interview_type": "TECHNICAL",
        "questions": ["What is a REST API?", "Explain database indexing.", "What is Docker?"],
    }
    transcript = [
        {"speaker": "INTERVIEWER", "text": "What is a REST API?"},
        {"speaker": "CANDIDATE", "text": "A REST API is an interface that uses HTTP methods to exchange data."},
    ]
    r = client.post("/turn", headers=HEADERS, json={
        "answer": "A REST API is an interface that uses HTTP methods to exchange data.",
        "plan": plan,
        "transcript": transcript,
    })
    assert r.status_code == 200
    data = r.json()
    assert data["finished"] is False
    assert "database" in data["response"].lower() or "indexing" in data["response"].lower()


def test_turn_finished_when_all_questions_answered():
    plan = {"questions": ["Q1"]}
    transcript = [
        {"speaker": "INTERVIEWER", "text": "Q1"},
        {"speaker": "CANDIDATE", "text": "My detailed answer about the topic with enough words."},
    ]
    r = client.post("/turn", headers=HEADERS, json={
        "answer": "My detailed answer about the topic with enough words.",
        "plan": plan,
        "transcript": transcript,
    })
    assert r.status_code == 200
    assert r.json()["finished"] is True


def test_evaluate_produces_scores():
    transcript = [
        {"speaker": "INTERVIEWER", "text": "What is a database index?"},
        {"speaker": "CANDIDATE", "text": "An index is a data structure that speeds up data retrieval. "
         "It works like a book index allowing the database to find rows without scanning all data."},
        {"speaker": "INTERVIEWER", "text": "What are trade-offs?"},
        {"speaker": "CANDIDATE", "text": "Indexes take up disk space and slow down writes because "
         "they need to be updated on every insert or update operation."},
    ]
    r = client.post("/evaluate", headers=HEADERS, json={"transcript": transcript, "difficulty": "INTERMEDIATE"})
    assert r.status_code == 200
    data = r.json()
    for key in ("overall_score", "technical_score", "problem_solving_score",
                "project_depth_score", "communication_score", "passed", "strengths", "weaknesses"):
        assert key in data, f"Missing key: {key}"
    assert 0 <= data["overall_score"] <= 100
    assert isinstance(data["passed"], bool)


def test_evaluate_empty_transcript():
    r = client.post("/evaluate", headers=HEADERS, json={"transcript": [], "difficulty": "BEGINNER"})
    assert r.status_code == 200
    data = r.json()
    assert data["overall_score"] == 0.0
    assert data["passed"] is False
