package com.rounds.telemetry;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RawInputHandlerTest {

    /** Structurally mirrors the Mojang packet so the reflective accessor is exercised. */
    public static final class ServerboundMovePlayerPacket {
        private final double x;
        private final double y;
        private final double z;
        private final float yaw;
        private final float pitch;
        private final boolean onGround;
        private final boolean hasPos;
        private final boolean hasRot;

        ServerboundMovePlayerPacket(double x, double y, double z, float yaw, float pitch,
                                    boolean onGround, boolean hasPos, boolean hasRot) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
            this.onGround = onGround;
            this.hasPos = hasPos;
            this.hasRot = hasRot;
        }

        public double getX() { return x; }
        public double getY() { return y; }
        public double getZ() { return z; }
        public float getYRot() { return yaw; }
        public float getXRot() { return pitch; }
        public boolean isOnGround() { return onGround; }
        public boolean hasPos() { return hasPos; }
        public boolean hasRot() { return hasRot; }
    }

    /** Mirrors the Spigot-mapped 1.20.4 packet, which exposes fields, not getters. */
    public static final class PacketPlayInFlying {
        private final double x;
        private final double y;
        private final double z;
        private final float yaw;
        private final float pitch;
        private final boolean onGround;
        private final boolean hasPos;
        private final boolean hasLook;

        PacketPlayInFlying(double x, double y, double z, float yaw, float pitch,
                           boolean onGround, boolean hasPos, boolean hasLook) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
            this.onGround = onGround;
            this.hasPos = hasPos;
            this.hasLook = hasLook;
        }
    }

    /** Mirrors the nested Mojang packet classes such as ...$PosRot. */
    public static final class Wire {
        public static final class ServerboundMovePlayerPacket {
            public static final class PosRot {
                private final double x;
                private final double y;
                private final double z;
                private final float yaw;
                private final float pitch;

                PosRot(double x, double y, double z, float yaw, float pitch) {
                    this.x = x;
                    this.y = y;
                    this.z = z;
                    this.yaw = yaw;
                    this.pitch = pitch;
                }

                public double getX() { return x; }
                public double getY() { return y; }
                public double getZ() { return z; }
                public float getYRot() { return yaw; }
                public float getXRot() { return pitch; }
                public boolean isOnGround() { return true; }
                public boolean hasPos() { return true; }
                public boolean hasRot() { return true; }
            }
        }
    }

    @Test
    void detectsNestedPacketSubclassByBinaryName() {
        List<RawInput> captured = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new RawInputHandler(UUID.randomUUID(), captured::add));

        channel.writeInbound(new Wire.ServerboundMovePlayerPacket.PosRot(
                3.0, 66.0, -2.0, 12.0f, 3.0f));

        assertEquals(1, captured.size());
        assertEquals(12.0f, captured.get(0).yaw(), 0.0001);
        channel.finish();
    }

    @Test
    void capturesRotationAndPosition() {
        List<RawInput> captured = new ArrayList<>();
        UUID id = UUID.randomUUID();
        EmbeddedChannel channel = new EmbeddedChannel(new RawInputHandler(id, captured::add));

        channel.writeInbound(new ServerboundMovePlayerPacket(
                1.5, 64.0, -3.5, 91.25f, -12.5f, true, true, true));

        assertEquals(1, captured.size());
        RawInput input = captured.get(0);
        assertEquals(id, input.playerId());
        assertEquals(1.5, input.x(), 0.0001);
        assertEquals(64.0, input.y(), 0.0001);
        assertEquals(-3.5, input.z(), 0.0001);
        assertEquals(91.25f, input.yaw(), 0.0001);
        assertEquals(-12.5f, input.pitch(), 0.0001);
        assertTrue(input.hasPos());
        assertTrue(input.hasRot());
        assertTrue(input.onGround());
        assertTrue(input.packetType().endsWith("ServerboundMovePlayerPacket"));
        channel.finish();
    }

    @Test
    void ignoresUnrelatedPackets() {
        List<RawInput> captured = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new RawInputHandler(UUID.randomUUID(), captured::add));

        channel.writeInbound("not a movement packet");
        channel.writeInbound(new Object());

        assertTrue(captured.isEmpty());
        channel.finish();
    }

    @Test
    void fallsBackToSpigotFields() {
        List<RawInput> captured = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new RawInputHandler(UUID.randomUUID(), captured::add));

        channel.writeInbound(new PacketPlayInFlying(
                -7.25, 70.0, 12.5, -45.5f, 22.25f, true, true, true));

        assertEquals(1, captured.size());
        RawInput input = captured.get(0);
        assertEquals(-7.25, input.x(), 0.0001);
        assertEquals(70.0, input.y(), 0.0001);
        assertEquals(12.5, input.z(), 0.0001);
        assertEquals(-45.5f, input.yaw(), 0.0001);
        assertEquals(22.25f, input.pitch(), 0.0001);
        assertTrue(input.hasPos());
        assertTrue(input.hasRot());
        assertTrue(input.onGround());
        channel.finish();
    }

    @Test
    void marksRotationOnlyPacket() {
        List<RawInput> captured = new ArrayList<>();
        EmbeddedChannel channel = new EmbeddedChannel(new RawInputHandler(UUID.randomUUID(), captured::add));

        channel.writeInbound(new ServerboundMovePlayerPacket(
                0.0, 64.0, 0.0, 45.0f, 0.0f, false, false, true));

        assertEquals(1, captured.size());
        assertFalse(captured.get(0).hasPos());
        assertTrue(captured.get(0).hasRot());
        channel.finish();
    }
}
