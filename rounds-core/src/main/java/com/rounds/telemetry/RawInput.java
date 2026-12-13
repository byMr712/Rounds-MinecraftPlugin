package com.rounds.telemetry;

import java.util.UUID;

/**
 * One client movement/look packet captured from the Netty pipeline.
 * This is the rawest input signal a server can observe: it arrives between
 * server ticks and carries the exact client-side rotation values.
 */
public record RawInput(
        UUID playerId,
        long nanoTime,
        long sequence,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        boolean onGround,
        boolean hasPos,
        boolean hasRot,
        String packetType
) {
}
