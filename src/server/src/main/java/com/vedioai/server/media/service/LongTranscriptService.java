package com.vedioai.server.media.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vedioai.server.common.mq.MqJobTypes;
import com.vedioai.server.common.mq.MqRoutes;
import com.vedioai.server.common.mq.OutboxService;
import com.vedioai.server.media.domain.TranscriptSegment;
import com.vedioai.server.media.repository.MediaTranscriptRepository;
import com.vedioai.server.media.service.AsrTranscriptionPort.TranscriptPayload;
import com.vedioai.server.media.service.AsrTranscriptionPort.WindowResult;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LongTranscriptService {
    static final int WINDOW_MS = 600_000;
    static final int OVERLAP_MS = 2_000;
    static final int MAX_ATTEMPTS = 3;
    public static final String UNKNOWN = "ASR_OUTCOME_UNKNOWN";

    private final JdbcTemplate db;
    private final MediaTranscriptRepository transcripts;
    private final OutboxService outbox;
    private final ObjectMapper json;

    public LongTranscriptService(JdbcTemplate db, MediaTranscriptRepository transcripts, OutboxService outbox, ObjectMapper json) {
        this.db = db;
        this.transcripts = transcripts;
        this.outbox = outbox;
        this.json = json;
    }

    public static boolean requiresSegments(Long durationMs) {
        return durationMs != null && durationMs > WINDOW_MS;
    }

    @Transactional
    public void await(String owner, long mediaId, long duration, String provider, String model,
            Dependent dependent, long id, long fence) {
        List<Long> assets = db.queryForList("""
                SELECT file_asset_id FROM media WHERE id = ? AND owner_id = ? AND status = 'READY'
                  AND file_asset_id IS NOT NULL FOR UPDATE
                """, Long.class, mediaId, owner);
        if (assets.isEmpty()) throw new MediaTranscriptService.MediaNotReadyException();
        long asset = assets.getFirst();
        // Serialize subscribers and publication for the same source.
        Job job = lockJob(mediaId);
        int parked = db.update("""
                UPDATE %s SET status = 'QUEUED', stage = 'WAITING_TRANSCRIPT',
                    attempt_no = GREATEST(attempt_no - 1, 0), lease_owner = NULL, lease_until = NULL,
                    mq_event_uid = NULL, next_attempt_at = NULL, execution_id = NULL
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """.formatted(dependent.table), id, fence);
        if (parked == 0) return;
        if (job == null) {
            int count = Math.toIntExact((duration - 1) / WINDOW_MS + 1);
            db.update("""
                    INSERT INTO media_transcription_job (media_id,file_asset_id,asr_provider,asr_model,duration_ms,window_ms,overlap_ms,total_parts)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, mediaId, asset, provider, model, duration, WINDOW_MS, OVERLAP_MS, count);
            List<Object[]> parts = new ArrayList<>();
            for (int part = 0; part < count; part++) {
                long start = (long) part * WINDOW_MS;
                long end = Math.min(duration, start + WINDOW_MS);
                parts.add(new Object[] {mediaId, part, start, end, Math.max(0, start - OVERLAP_MS), Math.min(duration, end + OVERLAP_MS)});
            }
            db.batchUpdate("""
                    INSERT INTO media_transcription_part (media_id,part_no,start_ms,end_ms,extract_start_ms,extract_end_ms)
                    VALUES (?,?,?,?,?,?)
                    """, parts);
            job = lockJob(mediaId);
        }
        if (job.asset() != asset) {
            failWaiting(mediaId, "ASR_SOURCE_CHANGED");
        } else if ("UNKNOWN".equals(job.status())) {
            failWaiting(mediaId, UNKNOWN);
        } else if ("READY".equals(job.status())) {
            wake(mediaId);
        } else if ("FAILED".equals(job.status())) {
            if ("TRANSCRIPT_EMPTY".equals(job.failure())) {
                failWaiting(mediaId, job.failure());
                return;
            }
            if (job.done() == job.total()) {
                publish(mediaId, owner, job);
                return;
            }
            if (!job.matches(provider, model) && hasUnsettledParts(mediaId)) {
                failWaiting(mediaId, "ASR_SOURCE_CHANGED");
                return;
            }
            db.update("""
                    UPDATE media_transcription_part SET status = 'QUEUED', attempt_no = 0, failure_code = NULL,
                      next_attempt_at = UTC_TIMESTAMP(3) WHERE media_id = ? AND status = 'FAILED'
                    """, mediaId);
            db.update("""
                    UPDATE media_transcription_job SET status = 'ACTIVE', failure_code = NULL, asr_provider = ?, asr_model = ?
                    WHERE media_id = ?
                    """, provider, model, mediaId);
        } else if (!job.matches(provider, model)) {
            failWaiting(mediaId, "ASR_SOURCE_CHANGED");
        }
    }

    private boolean hasUnsettledParts(long mediaId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM media_transcription_part
                  WHERE media_id = ? AND status IN ('RUNNING','SENDING','UNKNOWN'))
                """, Boolean.class, mediaId));
    }

    @Transactional
    public Part claim() {
        var parts = db.query("""
                SELECT p.*, j.asr_model AS job_model, j.asr_provider AS job_provider, j.status AS job_status, m.owner_id, a.object_key
                FROM media_transcription_part p JOIN media_transcription_job j ON j.media_id = p.media_id
                JOIN media m ON m.id = j.media_id AND m.file_asset_id = j.file_asset_id AND m.status = 'READY'
                JOIN file_asset a ON a.id = j.file_asset_id
                WHERE (j.status = 'ACTIVE' AND p.status = 'QUEUED' AND p.next_attempt_at <= UTC_TIMESTAMP(3))
                   OR (p.status IN ('RUNNING','SENDING') AND p.lease_until <= UTC_TIMESTAMP(3))
                ORDER BY (p.status = 'SENDING') DESC, p.part_no, p.id LIMIT 1 FOR UPDATE OF p SKIP LOCKED
                """, (rs, number) -> new Part(rs.getLong("id"), rs.getLong("media_id"), rs.getString("owner_id"),
                rs.getString("object_key"), rs.getString("job_provider"), rs.getString("job_model"), rs.getInt("part_no"),
                rs.getLong("extract_start_ms"), rs.getLong("extract_end_ms"), rs.getLong("fence_token") + 1,
                rs.getInt("attempt_no") + 1, rs.getString("status"), rs.getString("job_status")));
        if (parts.isEmpty()) return null;
        Part part = parts.getFirst();
        db.update("""
                UPDATE media_transcription_part SET status = 'RUNNING', fence_token = ?, attempt_no = ?,
                  lease_until = DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 5 MINUTE) WHERE id = ?
                """, part.fence(), part.attempt(), part.id());
        return part;
    }

    public boolean renew(Part part) {
        return db.update("""
                UPDATE media_transcription_part SET lease_until = DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 5 MINUTE)
                WHERE id = ? AND fence_token = ? AND status IN ('RUNNING','SENDING')
                """, part.id(), part.fence()) == 1;
    }

    public boolean markSending(Part part, String requestId) {
        return db.update("""
                UPDATE media_transcription_part p JOIN media_transcription_job j ON j.media_id = p.media_id
                SET p.status = 'SENDING', p.request_id = ?, p.asr_provider = j.asr_provider, p.asr_model = j.asr_model
                WHERE p.id = ? AND p.fence_token = ? AND p.status = 'RUNNING' AND j.status = 'ACTIVE'
                  AND j.asr_provider = ? AND j.asr_model = ? AND p.lease_until > UTC_TIMESTAMP(3)
                """, requestId, part.id(), part.fence(), part.provider(), part.model()) == 1;
    }

    public void defer(Part part, int delay) {
        db.update("""
                UPDATE media_transcription_part SET status = 'QUEUED', attempt_no = GREATEST(attempt_no - 1, 0),
                  lease_until = NULL, next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ? SECOND)
                WHERE id = ? AND fence_token = ? AND status = 'RUNNING'
                """, delay, part.id(), part.fence());
    }

    @Transactional
    public void fail(Part part, String code, Integer delay, String trace) {
        Job job = lockJob(part.media());
        if (job == null) return;
        boolean retry = delay != null && part.attempt() < MAX_ATTEMPTS;
        String status = retry ? "QUEUED" : UNKNOWN.equals(code) ? "UNKNOWN" : "FAILED";
        int updated = db.update("""
                UPDATE media_transcription_part SET status = ?, failure_code = ?, provider_trace_id = ?, lease_until = NULL,
                  next_attempt_at = DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ? SECOND)
                WHERE id = ? AND fence_token = ? AND status IN ('RUNNING','SENDING')
                """, status, code, traceId(trace), retry ? Math.max(part.attempt() * 5, delay) : 0, part.id(), part.fence());
        if (updated == 1 && !retry && ("ACTIVE".equals(job.status()) || UNKNOWN.equals(code))) {
            stopJob(part.media(), status, code);
        }
    }

    @Transactional
    public boolean complete(Part part, WindowResult result) {
        // Media deletion acquires the source row before removing its transcription records.
        if (db.queryForList("SELECT id FROM media WHERE id = ? AND status = 'READY' FOR SHARE", Long.class, part.media()).isEmpty()) return false;
        Job job = lockJob(part.media());
        if (job == null) return false;
        int updated = db.update("""
                UPDATE media_transcription_part SET status = 'SUCCEEDED', result_json = ?, provider_trace_id = ?,
                  billed_ms = ?, failure_code = NULL, lease_until = NULL
                WHERE id = ? AND fence_token = ? AND status = 'SENDING'
                """, encode(result.payload()), traceId(result.providerTraceId()), result.billedMs(), part.id(), part.fence());
        if (updated == 0) return false;
        db.update("UPDATE media_transcription_job SET done_parts = done_parts + 1 WHERE media_id = ?", part.media());
        if (job.done() + 1 == job.total() && "ACTIVE".equals(job.status())) publish(part.media(), part.owner(), job);
        return true;
    }

    private void publish(long mediaId, String owner, Job job) {
        List<Window> windows = db.query("""
                SELECT start_ms,end_ms,extract_start_ms,extract_end_ms,result_json
                FROM media_transcription_part WHERE media_id = ? AND status = 'SUCCEEDED' ORDER BY part_no
                """, (rs, index) -> new Window(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), decode(rs.getString(5))),
                mediaId);
        var merged = merge(windows);
        if (merged.segments().isEmpty()) {
            stopJob(mediaId, "FAILED", "TRANSCRIPT_EMPTY");
            return;
        }
        var models = db.query("""
                SELECT DISTINCT COALESCE(asr_provider, ?), COALESCE(asr_model, ?)
                FROM media_transcription_part WHERE media_id = ? AND status = 'SUCCEEDED'
                """, (rs, index) -> rs.getString(2), job.provider(), job.model(), mediaId);
        String model = models.size() == 1 ? models.getFirst() : "mixed";
        var claim = transcripts.tryClaimRunning(mediaId, owner, model, job.duration());
        boolean saved = claim.isPresent() && transcripts.saveReady(mediaId, owner, model, merged.language(),
                merged.fullText(), job.duration(), merged.segments(), claim.get());
        if (!saved && transcripts.findReadyText(owner, mediaId).isEmpty()) {
            stopJob(mediaId, "FAILED", "TRANSCRIPT_PUBLISH_FAILED");
            return;
        }
        db.update("UPDATE media_transcription_job SET status = 'READY', failure_code = NULL WHERE media_id = ?", mediaId);
        wake(mediaId);
    }

    static TranscriptPayload merge(List<Window> windows) {
        List<TimedSegment> candidates = new ArrayList<>();
        String language = null;
        for (int number = 0; number < windows.size(); number++) {
            Window window = windows.get(number);
            if (window.result() == null) continue;
            if (language == null) language = window.result().language();
            for (TranscriptSegment segment : window.result().segments()) {
                long start = Math.min(window.extractEnd(), window.extractStart() + segment.startMs());
                long end = Math.min(window.extractEnd(), window.extractStart() + segment.endMs());
                long midpoint = (start + end) / 2;
                boolean owned = midpoint >= window.start() && midpoint < window.end();
                boolean crossesBoundary = start < window.start() && end > window.start()
                        || start < window.end() && end > window.end();
                if (start < end && (owned || crossesBoundary)) {
                    candidates.add(new TimedSegment(new TranscriptSegment(0, start, end, segment.text()), number, owned));
                }
            }
        }
        candidates.sort(Comparator.comparingLong(item -> item.segment().startMs()));
        List<TimedSegment> distinct = new ArrayList<>();
        for (TimedSegment candidate : candidates) {
            int duplicate = adjacentDuplicate(distinct, candidate);
            if (duplicate < 0) {
                distinct.add(candidate);
            } else {
                TimedSegment previous = distinct.get(duplicate);
                if ((candidate.owned() && !previous.owned())
                        || normalize(candidate.segment().text()).length() > normalize(previous.segment().text()).length()) {
                    distinct.set(duplicate, candidate);
                }
            }
        }
        distinct.sort(Comparator.comparingLong(item -> item.segment().startMs()));
        List<TranscriptSegment> merged = new ArrayList<>();
        for (TimedSegment item : distinct) {
            var segment = item.segment();
            merged.add(new TranscriptSegment(merged.size(), segment.startMs(), segment.endMs(), segment.text()));
        }
        return new TranscriptPayload(String.join("\n", merged.stream().map(TranscriptSegment::text).toList()), language, List.copyOf(merged));
    }

    private static int adjacentDuplicate(List<TimedSegment> distinct, TimedSegment candidate) {
        var current = candidate.segment();
        for (int i = distinct.size() - 1; i >= 0; i--) {
            var item = distinct.get(i);
            var previous = item.segment();
            if (previous.startMs() < current.startMs() - OVERLAP_MS * 2L) break;
            if (Math.abs(item.window() - candidate.window()) != 1 || previous.endMs() <= current.startMs()) continue;
            String left = normalize(previous.text());
            String right = normalize(current.text());
            if (!left.isEmpty() && left.equals(right)) return i;
            String shorter = left.length() < right.length() ? left : right;
            String longer = left.length() < right.length() ? right : left;
            if (shorter.length() >= 6 && shorter.length() * 3 >= longer.length() * 2 && longer.contains(shorter)) return i;
        }
        return -1;
    }

    private static String normalize(String text) {
        return text.replaceAll("[\\p{P}\\p{Z}\\s]+", "");
    }

    private Job lockJob(long mediaId) {
        return db.query("""
                SELECT file_asset_id,asr_provider,asr_model,duration_ms,total_parts,done_parts,status,failure_code
                FROM media_transcription_job WHERE media_id = ? FOR UPDATE
                """, (rs, index) -> new Job(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getInt(5),
                rs.getInt(6), rs.getString(7), rs.getString(8)), mediaId).stream().findFirst().orElse(null);
    }

    private void stopJob(long mediaId, String status, String code) {
        db.update("UPDATE media_transcription_job SET status = ?, failure_code = ? WHERE media_id = ?", status, code, mediaId);
        failWaiting(mediaId, code);
    }

    private void wake(long mediaId) {
        for (Dependent target : Dependent.values()) {
            var ids = db.queryForList("SELECT " + target.uid + " FROM " + target.table
                    + " WHERE media_id = ? AND status = 'QUEUED' AND stage = 'WAITING_TRANSCRIPT' FOR UPDATE", String.class, mediaId);
            db.update("UPDATE " + target.table + " SET stage = 'QUEUED' WHERE media_id = ? AND status = 'QUEUED' AND stage = 'WAITING_TRANSCRIPT'", mediaId);
            for (String id : ids) outbox.enqueue(target.route, target.type, id);
        }
    }

    private void failWaiting(long mediaId, String code) {
        String message = switch (code) {
            case UNKNOWN -> "上游转写结果待核对，已保留完成的分段";
            case "ASR_UNAUTHORIZED", "ASR_NOT_CONFIGURED", "ASR_SOURCE_CHANGED" -> "语音转写配置不可用";
            case "ASR_PAYMENT_REQUIRED" -> "语音转写供应商账户余额不足，已保留完成的分段";
            case "ASR_TIMESTAMPS_MISSING" -> "转写服务未返回可用的句段时间戳";
            case "TRANSCRIPT_EMPTY" -> "音轨未识别出可用字幕";
            default -> "字幕分段失败，重试会复用已完成的分段";
        };
        for (Dependent target : Dependent.values()) {
            db.update("""
                    UPDATE %s SET status = 'FAILED', stage = 'FAILED', failure_code = ?, failure_message = ?,
                      finished_at = UTC_TIMESTAMP(3) WHERE media_id = ? AND status = 'QUEUED' AND stage = 'WAITING_TRANSCRIPT'
                    """.formatted(target.table), code, message, mediaId);
        }
    }

    private String encode(TranscriptPayload result) {
        try { return json.writeValueAsString(result); }
        catch (JsonProcessingException exception) { throw new IllegalStateException("Cannot encode ASR result", exception); }
    }

    private TranscriptPayload decode(String result) {
        try { return json.readValue(result, TranscriptPayload.class); }
        catch (JsonProcessingException exception) { throw new IllegalStateException("Cannot read ASR result", exception); }
    }

    private static String traceId(String trace) {
        return trace == null ? null : trace.substring(0, Math.min(trace.length(), 128));
    }

    public enum Dependent {
        STUDY("study_media_index", "index_job_uid", MqRoutes.STUDY_INDEX, MqJobTypes.STUDY_INDEX),
        ANALYSIS("analysis_run", "run_uid", MqRoutes.AI_ANALYSIS, MqJobTypes.ANALYSIS);

        private final String table;
        private final String uid;
        private final String route;
        private final String type;

        Dependent(String table, String uid, String route, String type) {
            this.table = table;
            this.uid = uid;
            this.route = route;
            this.type = type;
        }
    }

    private record Job(long asset, String provider, String model, long duration, int total, int done, String status, String failure) {
        boolean matches(String provider, String model) {
            return this.provider.equals(provider) && this.model.equals(model);
        }
    }
    record Window(long start, long end, long extractStart, long extractEnd, TranscriptPayload result) { }
    private record TimedSegment(TranscriptSegment segment, int window, boolean owned) { }
    public record Part(long id, long media, String owner, String objectKey, String provider, String model, int number,
            long start, long end, long fence, int attempt, String previousStatus, String jobStatus) {
        public String ref() { return "part-" + id; }
        public boolean exhausted() { return attempt > MAX_ATTEMPTS; }
    }
}
