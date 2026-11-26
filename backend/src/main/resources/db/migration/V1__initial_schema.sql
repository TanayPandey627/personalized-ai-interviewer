CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE app_user (
  id            UUID         PRIMARY KEY DEFAULT gen_random_uuid(),
  email         VARCHAR(320) NOT NULL UNIQUE,
  password_hash TEXT         NOT NULL,
  created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE resumes (
  id         UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id    UUID        NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  filename   TEXT        NOT NULL,
  content    TEXT        NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX resumes_user ON resumes(user_id);

CREATE TABLE interviews (
  id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
  user_id          UUID        NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
  resume_id        UUID        NOT NULL REFERENCES resumes(id),
  job_description  TEXT        NOT NULL,
  difficulty       VARCHAR(20) NOT NULL CHECK (difficulty IN ('BEGINNER','INTERMEDIATE','ADVANCED')),
  interview_type   VARCHAR(20) NOT NULL DEFAULT 'TECHNICAL' CHECK (interview_type IN ('TECHNICAL','PROJECT')),
  duration_minutes INT         NOT NULL CHECK (duration_minutes BETWEEN 5 AND 120),
  status           VARCHAR(24) NOT NULL DEFAULT 'CREATED'
                   CHECK (status IN ('CREATED','PREPARING','PLAN_FAILED','READY','IN_PROGRESS',
                                     'COMPLETED','INTERRUPTED','FAILED','EVALUATING',
                                     'EVALUATION_FAILED','EVALUATED')),
  plan             JSONB,
  transcript_status VARCHAR(20) NOT NULL DEFAULT 'STREAMING'
                    CHECK (transcript_status IN ('STREAMING','COMPLETE','PARTIAL')),
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  completed_at     TIMESTAMPTZ,
  version          INT         NOT NULL DEFAULT 0
);
CREATE INDEX interviews_user_created ON interviews(user_id, created_at DESC);
CREATE INDEX interviews_status ON interviews(status);

CREATE TABLE transcript_entries (
  interview_id    UUID        NOT NULL REFERENCES interviews(id) ON DELETE CASCADE,
  sequence_number INT         NOT NULL,
  speaker         VARCHAR(20) NOT NULL CHECK (speaker IN ('CANDIDATE','INTERVIEWER')),
  text            TEXT        NOT NULL,
  answer_status   VARCHAR(24) NOT NULL DEFAULT 'TRANSCRIBED'
                  CHECK (answer_status IN ('TRANSCRIBED','UNCLEAR','UNANSWERED','PARTIAL')),
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (interview_id, sequence_number)
);
CREATE INDEX transcript_interview ON transcript_entries(interview_id, sequence_number);

CREATE TABLE evaluations (
  interview_id          UUID          PRIMARY KEY REFERENCES interviews(id) ON DELETE CASCADE,
  overall_score         NUMERIC(5,2)  NOT NULL CHECK (overall_score BETWEEN 0 AND 100),
  technical_score       NUMERIC(5,2)  NOT NULL CHECK (technical_score BETWEEN 0 AND 100),
  problem_solving_score NUMERIC(5,2)  NOT NULL CHECK (problem_solving_score BETWEEN 0 AND 100),
  project_depth_score   NUMERIC(5,2)  NOT NULL CHECK (project_depth_score BETWEEN 0 AND 100),
  communication_score   NUMERIC(5,2)  NOT NULL CHECK (communication_score BETWEEN 0 AND 100),
  passed                BOOLEAN       NOT NULL,
  strengths             JSONB         NOT NULL DEFAULT '[]',
  weaknesses            JSONB         NOT NULL DEFAULT '[]',
  suggestions           JSONB         NOT NULL DEFAULT '[]',
  evidence              JSONB         NOT NULL DEFAULT '[]',
  partial               BOOLEAN       NOT NULL DEFAULT false,
  created_at            TIMESTAMPTZ   NOT NULL DEFAULT now()
);
