package com.rounds.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncJsonlWriterTest {

    @TempDir
    File tempDir;

    @Test
    void writesAndClosesPlainJsonl() throws Exception {
        File file = new File(tempDir, "events.jsonl");
        AsyncJsonlWriter writer = new AsyncJsonlWriter(file, false, 1000);
        writer.start();
        writer.write("{\"n\":1}");
        writer.write("{\"n\":2}");
        writer.closeAndWait(5000);
        assertEquals(2, writer.getWritten());
        assertEquals("closed", writer.getStatus());
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            assertEquals("{\"n\":1}", r.readLine());
            assertEquals("{\"n\":2}", r.readLine());
        }
    }

    @Test
    void writesGzipJsonl() throws Exception {
        File file = new File(tempDir, "events.jsonl.gz");
        AsyncJsonlWriter writer = new AsyncJsonlWriter(file, true, 1000);
        writer.start();
        writer.write("{\"n\":3}");
        writer.closeAndWait(5000);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new FileInputStream(file)), StandardCharsets.UTF_8))) {
            assertEquals("{\"n\":3}", r.readLine());
        }
    }

    @Test
    void dropsInsteadOfBlockingWhenQueueIsFull() {
        File file = new File(tempDir, "small.jsonl");
        AsyncJsonlWriter writer = new AsyncJsonlWriter(file, false, 64);
        // The queue is not started yet, so every offer beyond capacity is dropped.
        for (int i = 0; i < 100; i++) writer.write("{\"n\":" + i + "}");
        assertTrue(writer.getDropped() >= 36);
        writer.closeAndWait(1000);
    }
}
