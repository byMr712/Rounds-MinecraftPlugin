package com.rounds.telemetry;

import com.rounds.RoundsPlugin;
import com.rounds.nms.NmsBridge;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InputCaptureServiceTest {

    @Test
    void installsTapBeforePacketHandlerAndDrainsFrames() {
        UUID id = UUID.randomUUID();
        RoundsPlugin plugin = mock(RoundsPlugin.class);
        NmsBridge bridge = mock(NmsBridge.class);
        Player player = mock(Player.class);
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("packet_handler", new ChannelInboundHandlerAdapter());

        when(plugin.getNmsBridge()).thenReturn(bridge);
        when(plugin.getBotManager()).thenReturn(null);
        when(bridge.getNettyChannel(player)).thenReturn(channel);
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);

        InputCaptureService service = new InputCaptureService(plugin);
        assertTrue(service.install(player));
        assertNotNull(channel.pipeline().get(RawInputHandler.NAME));
        assertEquals(1, service.stats().taps());

        channel.writeInbound(new RawInputHandlerTest.ServerboundMovePlayerPacket(
                2.0, 65.0, 4.0, 180.0f, 5.0f, true, true, true));
        List<RawInput> drained = new ArrayList<>();
        service.drainAll(drained::add);

        assertEquals(1, drained.size());
        assertEquals(id, drained.get(0).playerId());
        assertEquals(180.0f, drained.get(0).yaw(), 0.0001);
        assertEquals(1, service.stats().packets());
        channel.finish();
    }
}
