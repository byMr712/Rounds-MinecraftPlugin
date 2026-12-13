package com.rounds.telemetry;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Reads movement/look packets without touching gameplay. The packet classes
 * differ between server mappings, so accessors are resolved once per class by
 * reflection and cached for the lifetime of the JVM.
 */
final class RawInputHandler extends ChannelDuplexHandler {

    static final String NAME = "rounds_input_tap";

    private static final Map<Class<?>, Accessor> ACCESSORS = new ConcurrentHashMap<>();

    private final UUID playerId;
    private final Consumer<RawInput> sink;
    private long sequence;

    RawInputHandler(UUID playerId, Consumer<RawInput> sink) {
        this.playerId = playerId;
        this.sink = sink;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        try {
            if (msg != null) {
                Accessor accessor = ACCESSORS.computeIfAbsent(msg.getClass(), Accessor::new);
                if (accessor.supported) {
                    sink.accept(accessor.read(playerId, sequence++, msg, System.nanoTime()));
                }
            }
        } catch (Throwable ignored) {
            // Never interfere with the network pipeline because of telemetry.
        }
        super.channelRead(ctx, msg);
    }

    private static final class Accessor {
        final boolean supported;
        final Method getX;
        final Method getY;
        final Method getZ;
        final Method getYaw;
        final Method getPitch;
        final Method getOnGround;
        final Method getHasPos;
        final Method getHasRot;
        final Field fieldX;
        final Field fieldY;
        final Field fieldZ;
        final Field fieldYaw;
        final Field fieldPitch;
        final Field fieldOnGround;
        final Field fieldHasPos;
        final Field fieldHasRot;
        final String packetType;

        Accessor(Class<?> type) {
            String name = type.getSimpleName();
            String binaryName = type.getName();
            boolean candidate = binaryName.contains("MovePlayerPacket")
                    || binaryName.contains("PacketPlayInFlying")
                    || binaryName.contains("MovePlayer");
            if (!candidate) {
                supported = false;
                getX = getY = getZ = getYaw = getPitch = getOnGround = getHasPos = getHasRot = null;
                fieldX = fieldY = fieldZ = fieldYaw = fieldPitch = fieldOnGround = fieldHasPos = fieldHasRot = null;
                packetType = name;
                return;
            }
            getX = method(type, "getX", "getPosX");
            getY = method(type, "getY", "getPosY");
            getZ = method(type, "getZ", "getPosZ");
            getYaw = method(type, "getYRot", "getYaw");
            getPitch = method(type, "getXRot", "getPitch");
            getOnGround = method(type, "isOnGround", "onGround");
            getHasPos = method(type, "hasPos", "hasPosition");
            getHasRot = method(type, "hasRot", "hasRotation", "hasLook");
            fieldX = field(type, "x", "posX");
            fieldY = field(type, "y", "posY");
            fieldZ = field(type, "z", "posZ");
            fieldYaw = field(type, "yRot", "yaw");
            fieldPitch = field(type, "xRot", "pitch");
            fieldOnGround = field(type, "onGround", "on_ground");
            fieldHasPos = field(type, "hasPos", "hasPosition");
            fieldHasRot = field(type, "hasRot", "hasRotation", "hasLook");
            supported = (getYaw != null || fieldYaw != null) && (getPitch != null || fieldPitch != null);
            packetType = type.getEnclosingClass() != null
                    ? type.getEnclosingClass().getSimpleName() + "$" + name
                    : name;
        }

        RawInput read(UUID playerId, long sequence, Object packet, long nanoTime) {
            double x = number(invoke(getX, packet), fieldX, packet, 0.0);
            double y = number(invoke(getY, packet), fieldY, packet, 0.0);
            double z = number(invoke(getZ, packet), fieldZ, packet, 0.0);
            float yaw = (float) number(invoke(getYaw, packet), fieldYaw, packet, 0.0);
            float pitch = (float) number(invoke(getPitch, packet), fieldPitch, packet, 0.0);
            boolean onGround = bool(invoke(getOnGround, packet), fieldOnGround, packet);
            boolean hasPos = bool(invoke(getHasPos, packet), fieldHasPos, packet);
            boolean hasRot = bool(invoke(getHasRot, packet), fieldHasRot, packet);
            return new RawInput(playerId, nanoTime, sequence, x, y, z, yaw, pitch,
                    onGround, hasPos, hasRot, packetType);
        }

        private static Object invoke(Method method, Object target) {
            if (method == null || target == null) return null;
            try {
                return method.invoke(target);
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static double number(Object value, Field field, Object target, double fallback) {
            if (value instanceof Number n) return n.doubleValue();
            if (field == null || target == null) return fallback;
            try {
                Object raw = field.get(target);
                return raw instanceof Number n ? n.doubleValue() : fallback;
            } catch (Throwable ignored) {
                return fallback;
            }
        }

        private static boolean bool(Object value, Field field, Object target) {
            if (value instanceof Boolean b) return b;
            if (field == null || target == null) return false;
            try {
                Object raw = field.get(target);
                return raw instanceof Boolean b && b;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static Method method(Class<?> type, String... names) {
            for (String name : names) {
                try {
                    Method m = type.getMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }

        private static Field field(Class<?> type, String... names) {
            for (String name : names) {
                Class<?> current = type;
                while (current != null && current != Object.class) {
                    try {
                        Field f = current.getDeclaredField(name);
                        f.setAccessible(true);
                        return f;
                    } catch (Throwable ignored) {
                        current = current.getSuperclass();
                    }
                }
            }
            return null;
        }
    }
}
