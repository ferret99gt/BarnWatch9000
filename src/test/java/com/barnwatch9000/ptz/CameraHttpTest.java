package com.barnwatch9000.ptz;

import com.barnwatch9000.db.Database;
import com.barnwatch9000.model.CameraDevice;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class CameraHttpTest
{
    private final BlockingQueue<String> queries = new LinkedBlockingQueue<>();
    private final CountDownLatch releaseMove = new CountDownLatch(1);
    private HttpServer server;
    private CameraDevice device;

    @BeforeEach
    void startCamera() throws Exception
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/cgi-bin/CGIProxy.fcgi", exchange -> {
            try (exchange)
            {
                String query = exchange.getRequestURI().getRawQuery();
                queries.add(query);
                if (query.startsWith("cmd=ptzMoveLeft&"))
                {
                    try
                    {
                        releaseMove.await(2, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException ex)
                    {
                        Thread.currentThread().interrupt();
                    }
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] body = "<point0>Gate</point0>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        device = camera("127.0.0.1");
    }

    private CameraDevice camera(String host)
    {
        return new CameraDevice("1", "Test", host, server.getAddress().getPort(), "a+b", "fakeSecret &?",
                "/sub", "/main", true, true, 0);
    }

    @AfterEach
    void stopCamera()
    {
        releaseMove.countDown();
        FoscamPtzController.awaitStops();
        server.stop(0);
    }

    @Test
    void releaseSupersedesQueuedMovesEvenIfInFlightMoveFails() throws Exception
    {
        FoscamPtzController.move(device, FoscamPtzController.Direction.LEFT);
        assertTrue(queries.poll(3, TimeUnit.SECONDS).startsWith("cmd=ptzMoveLeft&"));
        FoscamPtzController.move(device, FoscamPtzController.Direction.UP);
        FoscamPtzController.move(device, FoscamPtzController.Direction.DOWN);
        FoscamPtzController.stop(device);
        FoscamPtzController.startZoom(device, true);
        FoscamPtzController.stopZoom(device);
        assertTrue(queries.poll(3, TimeUnit.SECONDS).startsWith("cmd=zoomIn&"));
        assertTrue(queries.poll(3, TimeUnit.SECONDS).startsWith("cmd=zoomStop&"));
        releaseMove.countDown();
        FoscamPtzController.awaitStops();
        assertEquals(List.of("cmd=ptzStopRun&usr=a%2Bb&pwd=fakeSecret+%26%3F"), List.copyOf(queries));
    }

    @Test
    void releasePrecedesTheNextGesture() throws Exception
    {
        FoscamPtzController.move(device, FoscamPtzController.Direction.LEFT);
        assertNotNull(queries.poll(3, TimeUnit.SECONDS));
        FoscamPtzController.stop(device);
        FoscamPtzController.move(device, FoscamPtzController.Direction.DOWN);
        releaseMove.countDown();
        FoscamPtzController.awaitStops();
        assertEquals(List.of("cmd=ptzStopRun", "cmd=ptzMoveDown"),
                queries.stream().map(query -> query.split("&")[0]).toList());
    }

    @Test
    void presetsEncodeCredentialsAndNamesOnce() throws Exception
    {
        assertEquals(List.of("Gate"), FoscamPtzController.fetchPresets(device).get(4, TimeUnit.SECONDS));
        assertEquals("cmd=getPTZPresetPointList&usr=a%2Bb&pwd=fakeSecret+%26%3F", queries.remove());
        FoscamPtzController.goToPreset(device, "A+B & C");
        assertEquals("cmd=ptzGotoPresetPoint&usr=a%2Bb&pwd=fakeSecret+%26%3F&name=A%2BB+%26+C",
                queries.poll(3, TimeUnit.SECONDS));
    }

    @Test
    void malformedSavedCameraCannotCrashFocusOrLogItsPassword() throws Exception
    {
        assertEquals(List.of(), FoscamPtzController.fetchPresets(camera("bad host")).get());
        String log = Files.readString(Database.dataDirectory().resolve("barnwatch9000.log"));
        assertTrue(log.contains("getPTZPresetPointList"));
        assertFalse(log.contains("fakeSecret"));
    }
}
