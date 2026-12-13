package com.rounds.telemetry;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * Bounded, non-blocking JSONL writer. Server threads only enqueue strings;
 * a single daemon thread owns the file handle. When the queue is full lines
 * are dropped and counted instead of stalling a server tick.
 */
public final class AsyncJsonlWriter {

    private static final String POISON = "\u0000__telemetry_close__";

    private final File file;
    private final boolean gzip;
    private final BlockingQueue<String> queue;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicReference<String> status = new AtomicReference<>("open");
    private final Thread thread;

    public AsyncJsonlWriter(File file, boolean gzip, int queueSize) {
        this.file = file;
        this.gzip = gzip;
        this.queue = new ArrayBlockingQueue<>(Math.max(64, queueSize));
        this.thread = new Thread(this::runWriter, "Rounds-Telemetry-" + file.getName());
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.MIN_PRIORITY);
    }

    public void start() {
        thread.start();
    }

    public void write(String line) {
        if (line == null || line.isEmpty() || status.get().equals("closed")) return;
        if (!queue.offer(line)) {
            dropped.incrementAndGet();
        }
    }

    public long getWritten() {
        return written.get();
    }

    public long getDropped() {
        return dropped.get();
    }

    public int getQueueSize() {
        return queue.size();
    }

    public String getStatus() {
        return status.get();
    }

    public File getFile() {
        return file;
    }

    /**
     * Flushes the queue and closes the handle. Safe to call more than once.
     * The call is intentionally non-blocking for the server thread: a short
     * join lets the writer drain naturally, but a slow disk cannot freeze a tick.
     */
    public void close() {
        String previous = status.getAndSet("closing");
        if ("closed".equals(previous) || "error".equals(previous) || "closing".equals(previous)) return;
        queue.offer(POISON);
    }

    public void closeAndWait(long timeoutMs) {
        String previous = status.getAndSet("closing");
        if ("closed".equals(previous) || "error".equals(previous)) return;
        queue.offer(POISON);
        try {
            thread.join(Math.max(50L, timeoutMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void runWriter() {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(file);
             java.io.OutputStream os = gzip ? new GZIPOutputStream(fos, 8192) : fos;
             Writer writer = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8), 16384)) {
            status.set("running");
            while (true) {
                String line = queue.take();
                if (POISON.equals(line)) break;
                writer.write(line);
                writer.write('\n');
                written.incrementAndGet();
                // Drain a burst without extra take() contention.
                while (true) {
                    String next = queue.poll();
                    if (next == null) break;
                    if (POISON.equals(next)) {
                        writer.flush();
                        status.set("closed");
                        return;
                    }
                    writer.write(next);
                    writer.write('\n');
                    written.incrementAndGet();
                }
                writer.flush();
            }
            writer.flush();
            status.set("closed");
        } catch (IOException | InterruptedException e) {
            status.set("error");
            java.util.logging.Logger.getLogger("RoundsTelemetry")
                    .warning("Writer " + file.getName() + " failed: " + e);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    public String fileName() {
        return file.getName() + (gzip ? "" : "");
    }

    public boolean awaitClose(long timeoutMs) {
        try {
            thread.join(Math.max(1L, timeoutMs));
            return !thread.isAlive();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static {
        // Keep TimeUnit referenced so the class remains obviously thread-based on old toolchains.
        TimeUnit.MILLISECONDS.toMillis(1);
    }
}
