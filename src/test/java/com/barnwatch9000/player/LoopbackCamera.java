package com.barnwatch9000.player;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/** A single local RTSP session with interleaved H.264/RTP over TCP. */
final class LoopbackCamera implements AutoCloseable
{
    // One black and one white IDR, plus their SPS and PPS in the session description.
    // Generated with ffmpeg -f lavfi -i color=black:size=160x96:rate=20 -frames:v 1
    // -c:v libx264 -profile:v baseline -preset ultrafast -f h264 black.h264
    private static final String TAIL = "C9".repeat(8) + "D75D75".repeat(12) + "D75E";
    private static final byte[] BLACK = HexFormat.of().parseHex("6588843A2628000902C9" + TAIL);
    private static final byte[] WHITE = HexFormat.of().parseHex("6588843A26280008F649" + TAIL);
    private static final String SDP = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=Test\r\nt=0 0\r\n"
            + "a=control:*\r\nm=video 0 RTP/AVP 96\r\nc=IN IP4 127.0.0.1\r\n"
            + "a=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;"
            + "sprop-parameter-sets=Z0LACtoKNsBEAAADAAQAAAMAoDxImoA=,aM4PyA==\r\na=control:track1\r\n";

    private final ServerSocket server;
    private final Thread worker;
    volatile String requestedStream;
    volatile String transport;

    LoopbackCamera() throws IOException
    {
        server = new ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1"));
        worker = Thread.startVirtualThread(this::serve);
    }

    int port()
    {
        return server.getLocalPort();
    }

    private void serve()
    {
        try (Socket socket = server.accept())
        {
            socket.setSoTimeout(5000);
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            String request;
            while ((request = in.readLine()) != null)
            {
                String cseq = "";
                for (String header; (header = in.readLine()) != null && !header.isEmpty(); )
                {
                    if (header.startsWith("CSeq:")) cseq = header;
                    if (header.startsWith("Transport:")) transport = header;
                }
                String method = request.split(" ")[0];
                String response = switch (method)
                {
                    case "OPTIONS" -> "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n\r\n";
                    case "DESCRIBE" -> {
                        requestedStream = request.split(" ")[1];
                        yield "Content-Type: application/sdp\r\nContent-Base: " + requestedStream
                                + "/\r\nContent-Length: " + SDP.length() + "\r\n\r\n" + SDP;
                    }
                    case "SETUP" -> "Session: 12345\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n\r\n";
                    default -> "Session: 12345\r\n\r\n";
                };
                out.writeBytes("RTSP/1.0 200 OK\r\n" + cseq + "\r\n" + response);
                out.flush();
                if (method.equals("PLAY"))
                {
                    stream(out);
                    return;
                }
            }
        }
        catch (IOException | InterruptedException ignored)
        {
            // The test closes the socket or interrupts the worker after seeing both colors.
        }
    }

    private static void stream(DataOutputStream out) throws IOException, InterruptedException
    {
        for (int i = 0; i < 240; i++)
        {
            byte[] frame = (i / 6) % 2 == 0 ? WHITE : BLACK;
            sendPacket(out, i * 2, i * 4500, false, new byte[]{9, 16}); // Access unit delimiter
            sendPacket(out, i * 2 + 1, i * 4500, true, frame);
            out.flush();
            Thread.sleep(50);
        }
    }

    private static void sendPacket(DataOutputStream out, int sequence, int timestamp, boolean marker,
                                   byte[] data) throws IOException
    {
        out.writeShort(0x2400); // Interleaved channel 0
        out.writeShort(data.length + 12);
        out.writeShort(marker ? 0x80e0 : 0x8060); // RTP v2, payload type 96
        out.writeShort(sequence);
        out.writeInt(timestamp);
        out.writeInt(1);
        out.write(data);
    }

    @Override
    public void close() throws IOException
    {
        server.close();
        worker.interrupt();
    }
}
