package com.aiinterviewer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import jakarta.servlet.http.HttpServletRequest;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api")
class Api {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> DIFFICULTIES = Set.of("BEGINNER", "INTERMEDIATE", "ADVANCED");
    private static final Set<String> TYPES = Set.of("TECHNICAL", "PROJECT");

    private final JdbcTemplate db;
    private final PasswordEncoder passwords;
    private final Tokens tokens;
    private final RestClient ai;
    private final String internalToken;
    private final String lkUrl, lkClientUrl, lkKey, lkSecret, googleClientId;

    Api(JdbcTemplate db, PasswordEncoder passwords, Tokens tokens,
        @Value("${app.python-url}") String aiUrl,
        @Value("${app.internal-token}") String internalToken,
        @Value("${app.livekit-url}") String lkUrl,
        @Value("${app.livekit-client-url}") String lkClientUrl,
        @Value("${app.livekit-key}") String lkKey,
        @Value("${app.livekit-secret}") String lkSecret,
        @Value("${app.google-client-id}") String googleClientId) {
        this.db = db;
        this.passwords = passwords;
        this.tokens = tokens;
        this.ai = RestClient.builder().baseUrl(aiUrl)
            .defaultHeader("X-Service-Token", internalToken)
            .build();
        this.internalToken = internalToken;
        this.lkUrl = lkUrl;
        this.lkClientUrl = lkClientUrl;
        this.lkKey = lkKey;
        this.lkSecret = lkSecret;
        this.googleClientId = googleClientId;
    }

    // ── DTOs ──────────────────────────────────────────────────────────────────

    record Credentials(String email, String password) {}
    record GoogleCredential(String credential) {}
    record Auth(String token, String email) {}

    record InterviewSetup(UUID resumeId, String jobDescription, String difficulty,
                          String interviewType, int durationMinutes) {}

    record TranscriptEntry(int sequenceNumber, String speaker, String text, String answerStatus) {}
    record TranscriptBatch(List<TranscriptEntry> entries, Integer expectedFinalSeq) {}

    // ── Authentication ────────────────────────────────────────────────────────

    @PostMapping("/auth/register")
    ResponseEntity<?> register(@RequestBody Credentials c) {
        if (c.email() == null || !c.email().matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
                || c.password() == null || c.password().length() < 8)
            return ResponseEntity.badRequest()
                .body(Map.of("error", "Enter a valid email and password of at least 8 characters"));
        UUID id = UUID.randomUUID();
        try {
            db.update("INSERT INTO app_user(id,email,password_hash) VALUES(?,?,?)",
                id, c.email().toLowerCase(), passwords.encode(c.password()));
        } catch (Exception e) {
            return ResponseEntity.status(409).body(Map.of("error", "Email is already registered"));
        }
        return ResponseEntity.ok(new Auth(tokens.issue(id), c.email().toLowerCase()));
    }

    @PostMapping("/auth/login")
    ResponseEntity<?> login(@RequestBody Credentials c) {
        if (c.email() == null || c.password() == null)
            return ResponseEntity.status(401).body(Map.of("error", "Invalid email or password"));
        var rows = db.queryForList(
            "SELECT id,password_hash,email FROM app_user WHERE email=?", c.email().toLowerCase());
        if (rows.isEmpty() || !passwords.matches(c.password(), (String) rows.get(0).get("password_hash")))
            return ResponseEntity.status(401).body(Map.of("error", "Invalid email or password"));
        return ResponseEntity.ok(new Auth(tokens.issue((UUID) rows.get(0).get("id")),
            (String) rows.get(0).get("email")));
    }

    @PostMapping("/auth/google")
    ResponseEntity<?> googleAuth(@RequestBody GoogleCredential c) {
        if (googleClientId.isBlank())
            return ResponseEntity.status(503).body(Map.of("error", "Google Sign-In is not configured"));
        if (c.credential() == null || c.credential().isBlank())
            return ResponseEntity.status(401).body(Map.of("error", "Google credential is required"));
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> claims = RestClient.create("https://oauth2.googleapis.com")
                .get().uri(u -> u.path("/tokeninfo").queryParam("id_token", c.credential()).build())
                .retrieve().body(Map.class);
            if (claims == null
                    || !googleClientId.equals(claims.get("aud"))
                    || !Boolean.parseBoolean(String.valueOf(claims.get("email_verified")))
                    || claims.get("email") == null)
                return ResponseEntity.status(401).body(Map.of("error", "Google identity could not be verified"));
            String email = claims.get("email").toString().toLowerCase();
            var rows = db.queryForList("SELECT id FROM app_user WHERE email=?", email);
            UUID id;
            if (rows.isEmpty()) {
                id = UUID.randomUUID();
                db.update("INSERT INTO app_user(id,email,password_hash) VALUES(?,?,?)",
                    id, email, passwords.encode(UUID.randomUUID().toString()));
            } else {
                id = (UUID) rows.get(0).get("id");
            }
            return ResponseEntity.ok(new Auth(tokens.issue(id), email));
        } catch (Exception e) {
            return ResponseEntity.status(401).body(Map.of("error", "Google identity could not be verified"));
        }
    }

    @GetMapping("/auth/me")
    Map<String, Object> me() {
        return Map.of("id", userId(), "email",
            db.queryForObject("SELECT email FROM app_user WHERE id=?", String.class, userId()));
    }

    // ── Resumes ───────────────────────────────────────────────────────────────

    @PostMapping(value = "/resumes", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    Map<String, Object> uploadResume(@RequestPart("file") MultipartFile file) throws Exception {
        if (file.isEmpty() || file.getSize() > 5_000_000)
            throw new IllegalArgumentException("Resume must be non-empty and under 5 MB");
        String name = Objects.requireNonNullElse(file.getOriginalFilename(), "resume.txt").trim();
        String lower = name.toLowerCase();
        String content;
        if (lower.endsWith(".pdf")) {
            try (PDDocument pdf = Loader.loadPDF(file.getBytes())) {
                content = new PDFTextStripper().getText(pdf);
            } catch (Exception e) {
                throw new IllegalArgumentException("Could not read PDF — ensure it contains selectable text");
            }
        } else if (lower.endsWith(".docx")) {
            try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(file.getBytes()));
                 XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
                content = extractor.getText();
            } catch (Exception e) {
                throw new IllegalArgumentException("Could not read DOCX file");
            }
        } else if (lower.endsWith(".txt") || lower.endsWith(".md")) {
            content = new String(file.getBytes(), StandardCharsets.UTF_8);
        } else {
            throw new IllegalArgumentException("Supported formats: PDF, DOCX, TXT");
        }
        if (content == null || content.isBlank())
            throw new IllegalArgumentException("No readable text found in the uploaded file");
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO resumes(id,user_id,filename,content) VALUES(?,?,?,?)",
            id, userId(), name, content.strip());
        return Map.of("id", id, "filename", name);
    }

    @GetMapping("/resumes")
    List<Map<String, Object>> listResumes() {
        return db.queryForList(
            "SELECT id,filename,created_at FROM resumes WHERE user_id=? ORDER BY created_at DESC",
            userId());
    }

    @DeleteMapping("/resumes/{id}")
    ResponseEntity<?> deleteResume(@PathVariable UUID id) {
        int deleted = db.update("DELETE FROM resumes WHERE id=? AND user_id=?", id, userId());
        return deleted > 0 ? ResponseEntity.noContent().build()
            : ResponseEntity.notFound().build();
    }

    // ── Interviews ────────────────────────────────────────────────────────────

    @PostMapping("/interviews")
    Map<String, Object> createInterview(@RequestBody InterviewSetup s) {
        if (!DIFFICULTIES.contains(s.difficulty()))
            throw new IllegalArgumentException("Difficulty must be BEGINNER, INTERMEDIATE, or ADVANCED");
        String type = s.interviewType() != null ? s.interviewType().toUpperCase() : "TECHNICAL";
        if (!TYPES.contains(type))
            throw new IllegalArgumentException("Interview type must be TECHNICAL or PROJECT");
        if (s.durationMinutes() < 5 || s.durationMinutes() > 120)
            throw new IllegalArgumentException("Duration must be between 5 and 120 minutes");
        if (s.jobDescription() == null || s.jobDescription().isBlank())
            throw new IllegalArgumentException("Job description is required");

        var resumeRows = db.queryForList(
            "SELECT content FROM resumes WHERE id=? AND user_id=?", s.resumeId(), userId());
        if (resumeRows.isEmpty())
            throw new IllegalArgumentException("Resume not found");
        String resumeText = (String) resumeRows.get(0).get("content");

        UUID id = UUID.randomUUID();
        db.update("""
            INSERT INTO interviews(id,user_id,resume_id,job_description,difficulty,
                                   interview_type,duration_minutes,status)
            VALUES(?,?,?,?,?,?,?,'PREPARING')
            """, id, userId(), s.resumeId(), s.jobDescription(), s.difficulty(), type, s.durationMinutes());

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> plan = ai.post().uri("/plan")
                .body(Map.of(
                    "resume_text", resumeText,
                    "job_description", s.jobDescription(),
                    "difficulty", s.difficulty(),
                    "interview_type", type,
                    "duration_minutes", s.durationMinutes()))
                .retrieve().body(Map.class);
            db.update("UPDATE interviews SET plan=?::jsonb,status='READY',version=version+1 WHERE id=?",
                toJson(plan), id);
        } catch (Exception e) {
            db.update("UPDATE interviews SET status='PLAN_FAILED',version=version+1 WHERE id=?", id);
            throw new IllegalStateException("Plan generation failed: " + e.getMessage());
        }
        return interviewDetail(id);
    }

    @GetMapping("/interviews")
    List<Map<String, Object>> listInterviews() {
        return db.queryForList("""
            SELECT i.id,i.difficulty,i.interview_type,i.duration_minutes,i.status,
                   i.created_at,e.overall_score,e.passed
            FROM interviews i
            LEFT JOIN evaluations e ON e.interview_id=i.id
            WHERE i.user_id=?
            ORDER BY i.created_at DESC
            """, userId());
    }

    @GetMapping("/interviews/{id}")
    Map<String, Object> getInterview(@PathVariable UUID id) {
        return interviewDetail(id);
    }

    @PostMapping("/interviews/{id}/start")
    Map<String, Object> startInterview(@PathVariable UUID id) {
        requireOwnership(id);
        int updated = db.update(
            "UPDATE interviews SET status='IN_PROGRESS',version=version+1 WHERE id=? AND status='READY'", id);
        if (updated == 0)
            throw new IllegalArgumentException("Interview must be in READY status to start");
        // Insert first interviewer question from plan
        String planJson = db.queryForObject("SELECT plan::text FROM interviews WHERE id=?", String.class, id);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> plan = JSON.readValue(planJson, Map.class);
            @SuppressWarnings("unchecked")
            List<String> questions = (List<String>) plan.get("questions");
            if (questions != null && !questions.isEmpty()) {
                db.update("""
                    INSERT INTO transcript_entries(interview_id,sequence_number,speaker,text)
                    VALUES(?,1,'INTERVIEWER',?) ON CONFLICT DO NOTHING
                    """, id, questions.get(0));
            }
        } catch (Exception ignored) {}
        return interviewDetail(id);
    }

    @PostMapping("/interviews/{id}/turn")
    Map<String, Object> submitTurn(@PathVariable UUID id, @RequestBody Map<String, String> body) {
        requireOwnership(id);
        requireStatus(id, "IN_PROGRESS");
        String text = body.getOrDefault("text", "").strip();
        if (text.isEmpty()) throw new IllegalArgumentException("Answer text is required");

        int nextSeq = db.queryForObject(
            "SELECT COALESCE(MAX(sequence_number),0)+1 FROM transcript_entries WHERE interview_id=?",
            Integer.class, id);
        db.update("""
            INSERT INTO transcript_entries(interview_id,sequence_number,speaker,text)
            VALUES(?,?,'CANDIDATE',?)
            """, id, nextSeq, text);

        @SuppressWarnings("unchecked")
        Map<String, Object> turnResult = ai.post().uri("/turn")
            .body(Map.of(
                "answer", text,
                "plan", fromJson(db.queryForObject("SELECT plan::text FROM interviews WHERE id=?", String.class, id)),
                "transcript", getTranscript(id)))
            .retrieve().body(Map.class);

        int aiSeq = nextSeq + 1;
        String aiResponse = String.valueOf(turnResult.getOrDefault("response", ""));
        db.update("""
            INSERT INTO transcript_entries(interview_id,sequence_number,speaker,text)
            VALUES(?,?,'INTERVIEWER',?)
            """, id, aiSeq, aiResponse);

        return Map.of("response", aiResponse,
            "finished", Boolean.TRUE.equals(turnResult.get("finished")));
    }

    @PostMapping("/interviews/{id}/end")
    Map<String, Object> endInterview(@PathVariable UUID id) {
        requireOwnership(id);
        int updated = db.update("""
            UPDATE interviews
            SET status='EVALUATING', completed_at=now(),
                transcript_status='COMPLETE', version=version+1
            WHERE id=? AND status='IN_PROGRESS'
            """, id);
        if (updated == 0)
            throw new IllegalArgumentException("Only an active interview can be ended");

        try {
            String difficulty = db.queryForObject(
                "SELECT difficulty FROM interviews WHERE id=?", String.class, id);
            @SuppressWarnings("unchecked")
            Map<String, Object> result = ai.post().uri("/evaluate")
                .body(Map.of("transcript", getTranscript(id), "difficulty", difficulty))
                .retrieve().body(Map.class);

            db.update("""
                INSERT INTO evaluations(interview_id,overall_score,technical_score,
                    problem_solving_score,project_depth_score,communication_score,
                    passed,strengths,weaknesses,suggestions,evidence,partial)
                VALUES(?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,false)
                ON CONFLICT(interview_id) DO NOTHING
                """,
                id,
                result.get("overall_score"), result.get("technical_score"),
                result.get("problem_solving_score"), result.get("project_depth_score"),
                result.get("communication_score"), result.get("passed"),
                toJson(result.get("strengths")), toJson(result.get("weaknesses")),
                toJson(result.get("suggestions")), toJson(result.get("evidence")));

            db.update("UPDATE interviews SET status='EVALUATED',version=version+1 WHERE id=?", id);
        } catch (Exception e) {
            db.update("UPDATE interviews SET status='EVALUATION_FAILED',version=version+1 WHERE id=?", id);
            throw new IllegalStateException("Evaluation failed: " + e.getMessage());
        }
        return interviewDetail(id);
    }

    // ── Reports ───────────────────────────────────────────────────────────────

    @GetMapping("/interviews/{id}/report")
    Map<String, Object> getReport(@PathVariable UUID id) {
        requireOwnership(id);
        var rows = db.queryForList(
            "SELECT status FROM interviews WHERE id=?", id);
        if (rows.isEmpty()) throw new NoSuchElementException("Interview not found");
        return interviewDetail(id);
    }

    @GetMapping(value = "/interviews/{id}/report.pdf", produces = "application/pdf")
    ResponseEntity<byte[]> downloadPdf(@PathVariable UUID id) throws Exception {
        requireOwnership(id);
        Map<String, Object> d = interviewDetail(id);
        if (!"EVALUATED".equals(d.get("status")))
            throw new IllegalArgumentException("Report is only available after evaluation completes");

        List<String> lines = new ArrayList<>();
        lines.add("AI INTERVIEW REPORT");
        lines.add("===================");
        lines.add("Status: " + d.get("status") + " | Type: " + d.get("interview_type") + " | Difficulty: " + d.get("difficulty"));
        lines.add("Duration: " + d.get("duration_minutes") + " minutes");
        lines.add("");
        lines.add("SCORES");
        lines.add("------");
        lines.add("Overall:          " + d.get("overall_score") + " / 100");
        lines.add("Technical:        " + d.get("technical_score"));
        lines.add("Problem Solving:  " + d.get("problem_solving_score"));
        lines.add("Project Depth:    " + d.get("project_depth_score"));
        lines.add("Communication:    " + d.get("communication_score"));
        lines.add("Result:           " + (Boolean.TRUE.equals(d.get("passed")) ? "PASS" : "FAIL"));
        lines.add("");

        addJsonList(lines, "STRENGTHS", d.get("strengths"));
        addJsonList(lines, "AREAS TO IMPROVE", d.get("weaknesses"));
        addJsonList(lines, "SUGGESTIONS", d.get("suggestions"));

        lines.add("");
        lines.add("TRANSCRIPT");
        lines.add("----------");
        for (Object item : (List<?>) d.get("transcript")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> t = (Map<String, Object>) item;
            lines.add(("INTERVIEWER".equals(t.get("speaker")) ? "Interviewer" : "You") + ": " + t.get("text"));
        }

        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            PDType1Font bold = new PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD);
            final int pageSize = 48;
            for (int start = 0; start < lines.size(); start += pageSize) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.newLineAtOffset(40, 760);
                    int end = Math.min(start + pageSize, lines.size());
                    for (String line : lines.subList(start, end)) {
                        boolean isHeader = line.equals(line.toUpperCase()) && line.length() > 2 && !line.startsWith(" ");
                        cs.setFont(isHeader ? bold : font, isHeader ? 11 : 10);
                        String safe = line.replaceAll("[^\\x20-\\x7E]", "?");
                        for (int i = 0; i < Math.max(1, safe.length()); i += 90) {
                            cs.showText(safe.substring(i, Math.min(i + 90, safe.length())));
                            cs.newLineAtOffset(0, -14);
                        }
                    }
                    cs.endText();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=interview-" + id + ".pdf")
                .contentType(MediaType.APPLICATION_PDF)
                .body(out.toByteArray());
        }
    }

    // ── LiveKit ───────────────────────────────────────────────────────────────

    @PostMapping("/interviews/{id}/livekit-token")
    Map<String, Object> livekitToken(@PathVariable UUID id) {
        requireOwnership(id);
        if (lkUrl.isBlank() || lkKey.isBlank() || lkSecret.isBlank())
            return Map.of("enabled", false,
                "message", "LiveKit credentials not configured. Text/browser-speech mode is available.");
        String room = "interview-" + id;
        return Map.of("enabled", true, "url", lkClientUrl, "token", buildLivekitToken(room, userId().toString()));
    }

    // ── Internal (Python agent → Spring Boot) ─────────────────────────────────

    @PostMapping("/internal/interviews/{id}/transcript-batch")
    Map<String, Object> internalTranscriptBatch(@PathVariable UUID id, @RequestBody TranscriptBatch batch) {
        requireServiceToken();
        if (db.queryForObject("SELECT count(*) FROM interviews WHERE id=?", Integer.class, id) == 0)
            throw new NoSuchElementException("Interview not found");
        for (TranscriptEntry e : batch.entries()) {
            db.update("""
                INSERT INTO transcript_entries(interview_id,sequence_number,speaker,text,answer_status)
                VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                """, id, e.sequenceNumber(), e.speaker(), e.text(),
                e.answerStatus() != null ? e.answerStatus() : "TRANSCRIBED");
        }
        int max = db.queryForObject(
            "SELECT COALESCE(MAX(sequence_number),0) FROM transcript_entries WHERE interview_id=?",
            Integer.class, id);
        // Check completeness if expectedFinalSeq provided
        if (batch.expectedFinalSeq() != null && batch.expectedFinalSeq() > 0) {
            String transcriptStatus = max >= batch.expectedFinalSeq() ? "COMPLETE" : "PARTIAL";
            db.update("UPDATE interviews SET transcript_status=? WHERE id=?", transcriptStatus, id);
        }
        return Map.of("persistedThroughSeq", max);
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return Map.of("status", "ok");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Map<String, Object> interviewDetail(UUID id) {
        requireOwnership(id);
        var rows = db.queryForList("""
            SELECT i.id,i.difficulty,i.interview_type,i.duration_minutes,i.status,
                   i.job_description,i.created_at,i.completed_at,
                   i.plan::text AS plan,i.transcript_status,
                   e.overall_score,e.technical_score,e.problem_solving_score,
                   e.project_depth_score,e.communication_score,e.passed,
                   e.strengths::text AS strengths,e.weaknesses::text AS weaknesses,
                   e.suggestions::text AS suggestions,e.evidence::text AS evidence,
                   e.partial AS eval_partial
            FROM interviews i
            LEFT JOIN evaluations e ON e.interview_id=i.id
            WHERE i.id=?
            """, id);
        if (rows.isEmpty()) throw new NoSuchElementException("Interview not found");
        var d = new LinkedHashMap<>(rows.get(0));
        for (String k : List.of("plan", "strengths", "weaknesses", "suggestions", "evidence")) {
            Object v = d.get(k);
            if (v instanceof String s && s != null) {
                try { d.put(k, JSON.readValue(s, Object.class)); } catch (Exception ignored) {}
            }
        }
        d.put("transcript", getTranscript(id));
        return d;
    }

    private List<Map<String, Object>> getTranscript(UUID id) {
        return db.queryForList("""
            SELECT sequence_number,speaker,text,answer_status,created_at
            FROM transcript_entries WHERE interview_id=? ORDER BY sequence_number
            """, id);
    }

    private void requireOwnership(UUID id) {
        Integer count = db.queryForObject(
            "SELECT count(*) FROM interviews WHERE id=? AND user_id=?", Integer.class, id, userId());
        if (count == null || count == 0)
            throw new NoSuchElementException("Interview not found");
    }

    private void requireStatus(UUID id, String status) {
        Integer count = db.queryForObject(
            "SELECT count(*) FROM interviews WHERE id=? AND status=?", Integer.class, id, status);
        if (count == null || count == 0)
            throw new IllegalArgumentException("Interview is not in " + status + " status");
    }

    private void requireServiceToken() {
        HttpServletRequest req = ((ServletRequestAttributes)
            RequestContextHolder.currentRequestAttributes()).getRequest();
        String t = req.getHeader("X-Service-Token");
        if (!internalToken.equals(t))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid service token");
    }

    private UUID userId() {
        return UUID.fromString(
            (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
    }

    private static String toJson(Object v) {
        try { return JSON.writeValueAsString(v); }
        catch (Exception e) { throw new IllegalArgumentException(e); }
    }

    private static Object fromJson(String s) {
        try { return JSON.readValue(s, Object.class); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid JSON: " + e.getMessage()); }
    }

    @SuppressWarnings("unchecked")
    private static void addJsonList(List<String> lines, String heading, Object value) {
        lines.add(heading);
        lines.add("-".repeat(heading.length()));
        if (value instanceof List<?> list) {
            for (Object item : list) lines.add("• " + item);
        } else if (value != null) {
            lines.add("• " + value);
        }
        lines.add("");
    }

    private String buildLivekitToken(String room, String identity) {
        try {
            String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
            String payload = b64("{\"iss\":\"" + lkKey + "\",\"sub\":\"" + identity
                + "\",\"nbf\":" + (Instant.now().getEpochSecond() - 5)
                + ",\"exp\":" + (Instant.now().getEpochSecond() + 3600)
                + ",\"video\":{\"roomJoin\":true,\"room\":\"" + room
                + "\",\"canPublish\":true,\"canSubscribe\":true}}");
            String data = header + "." + payload;
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(lkSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return data + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Could not generate LiveKit token", e);
        }
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    // ── Exception Handlers ────────────────────────────────────────────────────

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<?> handleBadRequest(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<?> handleNotFound(Exception e) {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<?> handleServiceError(Exception e) {
        return ResponseEntity.status(503).body(Map.of("error", e.getMessage()));
    }
}
