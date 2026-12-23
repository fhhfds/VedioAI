package com.vedioai.server.common.media;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import io.micrometer.core.instrument.MeterRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Executes external media processes (ffmpeg/ffprobe) with bounded concurrency, deadlock-safe
 * async stream draining, 8KB tail stderr retention, timeout force-kill, and Micrometer timing.
 */
@Component
public class ProcessRunner {

    public static final int DEFAULT_STDERR_TAIL_BYTES = 8 * 1024;
    private static final int MAX_STDOUT_BYTES = 512 * 1024;
    private static final Pattern QUERY_SECRET_PATTERN = Pattern.compile("(https?://[^\\s?\"']+)\\?[^\\s\"']+");
    private static final Logger log = LoggerFactory.getLogger(ProcessRunner.class);

    private final Semaphore concurrencyGuard;
    private final MeterRegistry meterRegistry;
    private final int stderrTailBytes;

    @Autowired
    public ProcessRunner(
            @Value("${vedioai.ffmpeg.max-concurrency:2}") int maxConcurrency,
            MeterRegistry meterRegistry) {

        this(maxConcurrency, DEFAULT_STDERR_TAIL_BYTES, meterRegistry);
    }

    ProcessRunner(int maxConcurrency, int stderrTailBytes, MeterRegistry meterRegistry) {
        this.concurrencyGuard = new Semaphore(Math.max(1, maxConcurrency), true);
        this.stderrTailBytes = Math.max(256, stderrTailBytes);
        this.meterRegistry = meterRegistry;
    }

    /**
     * Runs a heavy media command (e.g. ffmpeg) guarded by the process-wide concurrency semaphore.
     * Both stdout and stderr are drained into the bounded 8KB tail buffer.
     */
    public ProcessResult runMedia(String operation, List<String> command, Duration timeout)
            throws IOException, InterruptedException {

        return execute(operation, command, timeout, false, true);
    }

    /**
     * Runs a lightweight probe command (e.g. ffprobe) capturing stdout for parsing and retaining
     * bounded stderr diagnostics without blocking on heavy transcode slots.
     */
    public ProcessResult runProbe(String operation, List<String> command, Duration timeout)
            throws IOException, InterruptedException {

        return execute(operation, command, timeout, true, false);
    }

    public ProcessResult execute(
            String operation,
            List<String> command,
            Duration timeout,
            boolean captureStdout,
            boolean limitConcurrency) throws IOException, InterruptedException {

        if (limitConcurrency) {
            concurrencyGuard.acquire();
        }
        long startedNanos = System.nanoTime();
        String outcome = "error";
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            if (!captureStdout) {
                builder.redirectErrorStream(true);
            }
            Process process = builder.start();

            BoundedTailBuffer tailBuffer = new BoundedTailBuffer(stderrTailBytes);
            ByteArrayOutputStream stdoutBuffer = captureStdout ? new ByteArrayOutputStream() : null;

            Thread stdoutDrainer = null;
            Thread stderrDrainer;
            if (captureStdout) {
                stdoutDrainer = Thread.ofVirtual().name("proc-out-" + operation).start(() ->
                        drainBoundedHead(process.getInputStream(), stdoutBuffer, MAX_STDOUT_BYTES));
                stderrDrainer = Thread.ofVirtual().name("proc-err-" + operation).start(() ->
                        drainTail(process.getErrorStream(), tailBuffer));
            } else {
                stderrDrainer = Thread.ofVirtual().name("proc-io-" + operation).start(() ->
                        drainTail(process.getInputStream(), tailBuffer));
            }

            boolean finished;
            try {
                finished = process.waitFor(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                joinQuietly(stdoutDrainer);
                joinQuietly(stderrDrainer);
                Thread.currentThread().interrupt();
                throw exception;
            }

            boolean timedOut = !finished;
            int exitCode;
            if (timedOut) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
                exitCode = -1;
                outcome = "timeout";
            } else {
                exitCode = process.exitValue();
                outcome = exitCode == 0 ? "ok" : "failed";
            }

            joinQuietly(stdoutDrainer);
            joinQuietly(stderrDrainer);

            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            String stdout = stdoutBuffer == null
                    ? ""
                    : stdoutBuffer.toString(StandardCharsets.UTF_8);
            String stderrTail = sanitize(tailBuffer.asUtf8String());

            if (timedOut) {
                log.warn("process_timed_out operation={} timeoutMs={} tail={}",
                        operation, timeout.toMillis(), summarize(stderrTail));
            } else if (exitCode != 0) {
                log.warn("process_failed operation={} exitCode={} durationMs={} tail={}",
                        operation, exitCode, durationMs, summarize(stderrTail));
            }

            return new ProcessResult(exitCode, stdout, stderrTail, durationMs, timedOut);
        } finally {
            meterRegistry.timer(
                            "vedioai.process.duration",
                            "operation", operation,
                            "outcome", outcome)
                    .record(System.nanoTime() - startedNanos, TimeUnit.NANOSECONDS);
            if (limitConcurrency) {
                concurrencyGuard.release();
            }
        }
    }

    static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return QUERY_SECRET_PATTERN.matcher(raw).replaceAll("$1?<redacted>");
    }

    private static String summarize(String text) {
        if (text == null || text.isBlank()) {
            return "<empty>";
        }
        String compact = text.replace('\r', ' ').replace('\n', ' ').trim();
        return compact.length() > 400 ? compact.substring(compact.length() - 400) : compact;
    }

    private static void drainTail(InputStream input, BoundedTailBuffer target) {
        byte[] buffer = new byte[4096];
        try (InputStream stream = input) {
            int read;
            while ((read = stream.read(buffer)) != -1) {
                target.write(buffer, 0, read);
            }
        } catch (IOException ignored) {
            // Pipe closed when process exits or is forcibly terminated.
        }
    }

    private static void drainBoundedHead(
            InputStream input,
            ByteArrayOutputStream target,
            int maxBytes) {

        byte[] buffer = new byte[4096];
        int written = 0;
        try (InputStream stream = input) {
            int read;
            while ((read = stream.read(buffer)) != -1) {
                int remaining = maxBytes - written;
                if (remaining > 0) {
                    int toWrite = Math.min(remaining, read);
                    target.write(buffer, 0, toWrite);
                    written += toWrite;
                }
            }
        } catch (IOException ignored) {
            // Pipe closed when process exits or is forcibly terminated.
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(2_000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    public record ProcessResult(
            int exitCode,
            String stdout,
            String stderrTail,
            long durationMs,
            boolean timedOut) {

        public boolean succeeded() {
            return !timedOut && exitCode == 0;
        }
    }

    static final class BoundedTailBuffer {

        private final byte[] ring;
        private int writePos;
        private int count;

        BoundedTailBuffer(int capacity) {
            this.ring = new byte[capacity];
        }

        void write(byte[] data, int offset, int length) {
            if (length <= 0) {
                return;
            }
            if (length >= ring.length) {
                System.arraycopy(data, offset + length - ring.length, ring, 0, ring.length);
                writePos = 0;
                count = ring.length;
                return;
            }
            int first = Math.min(length, ring.length - writePos);
            System.arraycopy(data, offset, ring, writePos, first);
            int remaining = length - first;
            if (remaining > 0) {
                System.arraycopy(data, offset + first, ring, 0, remaining);
            }
            writePos = (writePos + length) % ring.length;
            count = Math.min(ring.length, count + length);
        }

        byte[] toByteArray() {
            byte[] result = new byte[count];
            if (count == 0) {
                return result;
            }
            int start = (writePos - count + ring.length) % ring.length;
            int first = Math.min(count, ring.length - start);
            System.arraycopy(ring, start, result, 0, first);
            int remaining = count - first;
            if (remaining > 0) {
                System.arraycopy(ring, 0, result, first, remaining);
            }
            return result;
        }

        String asUtf8String() {
            return new String(toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
