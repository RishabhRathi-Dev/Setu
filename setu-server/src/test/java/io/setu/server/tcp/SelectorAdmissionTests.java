package io.setu.server.tcp;

import io.setu.core.protocol.FrameCodec;
import io.setu.server.dispatcher.RequestHandler;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.SocketChannel;

import static org.junit.jupiter.api.Assertions.*;

class SelectorAdmissionTests {
    @Test void socketClosedDuringSetupReturnsCreditAndLeavesListenerUsable() throws Exception {
        RequestHandler echo = bytes -> bytes;
        try (var server = new SelectorTcpServer(new InetSocketAddress("127.0.0.1", 0), 1024,
                new TcpServerOptions(1, 16, 5000), echo)) {
            server.start();
            // Force configureBlocking to fail after the connection has reserved its buffer credit.
            var closed = SocketChannel.open();
            closed.close();
            server.registerClient(closed);
            assertEquals(0, server.inFlightRequestBytes());
            assertEquals(0, server.operationalGauges().get("connections_active"));
            try (var socket = new Socket()) {
                socket.connect(server.localAddress(), 2000);
                socket.setSoTimeout(3000);
                byte[] payload = {1, 2};
                FrameCodec.writeFrame(new DataOutputStream(socket.getOutputStream()), payload, 1024);
                assertArrayEquals(payload, FrameCodec.readFrame(new DataInputStream(socket.getInputStream()), 1024));
            }
        }
    }
}
