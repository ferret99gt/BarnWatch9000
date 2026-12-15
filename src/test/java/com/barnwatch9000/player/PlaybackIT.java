package com.barnwatch9000.player;

import com.barnwatch9000.FxTest;
import com.barnwatch9000.model.CameraDevice;
import javafx.scene.control.Label;
import javafx.scene.image.ImageView;
import javafx.scene.paint.Color;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PlaybackIT extends FxTest
{
    @Test
    void decodesChangingPixelsOnFourTilesAndReconnects(@TempDir Path directory) throws Exception
    {
        Path clip = directory.resolve("test video.y4m");
        generateClip(clip);
        assertTrue(VlcSupport.ensureAvailable(), VlcSupport::status);
        try (VlcRuntime runtime = new VlcRuntime())
        {
            String version = runtime.version();
            System.out.println("Playback test using libVLC " + version);
            String expected = System.getProperty("vlc.version");
            if (expected != null)
            {
                assertTrue(version.startsWith(expected + " ") || version.equals(expected), version);
            }
            List<VlcCameraTile> tiles = new ArrayList<>();
            try
            {
                onFx(() -> {
                    for (int i = 0; i < 4; i++)
                    {
                        var camera = new CameraDevice("id" + i, "Test", "localhost", 554, "", "",
                                "/videoSub", "/videoMain", false, false, i);
                        tiles.add(new VlcCameraTile(camera, false, runtime, clip.toUri().toString()));
                    }
                    return null;
                });
                awaitChangingPixels(tiles);
                onFx(() -> {
                    var tile = tiles.getFirst();
                    assertFalse(status(tile).isVisible());
                    tile.checkForStall(System.nanoTime() + TimeUnit.SECONDS.toNanos(6));
                    assertTrue(status(tile).isVisible());
                    assertTrue(status(tile).getText().contains("No new frames"));
                    tile.reconnect();
                    tile.reconnect();
                    assertNull(view(tiles.getFirst()).getImage());
                    return null;
                });
                awaitChangingPixels(List.of(tiles.getFirst()));
            }
            finally
            {
                onFx(() -> {
                    for (VlcCameraTile tile : tiles)
                    {
                        tile.dispose();
                        tile.dispose();
                        tile.reconnect();
                        assertNull(view(tile).getImage());
                    }
                    return null;
                });
            }
        }
    }

    @Test
    void playsH264OverRtspTcpThroughTheCameraUrl() throws Exception
    {
        assertTrue(VlcSupport.ensureAvailable(), VlcSupport::status);
        try (LoopbackCamera source = new LoopbackCamera(); VlcRuntime runtime = new VlcRuntime())
        {
            var camera = new CameraDevice("rtsp", "Test", "127.0.0.1", source.port(), "", "",
                    "/videoSub", "/videoMain", false, false, 0);
            var tile = onFx(() -> new VlcCameraTile(camera, true, runtime));
            try
            {
                awaitChangingPixels(List.of(tile));
                assertEquals(camera.streamUrl(true), source.requestedStream);
                assertTrue(source.transport.contains("RTP/AVP/TCP"), source.transport);
            }
            finally
            {
                source.close();
                onFx(() -> {
                    tile.dispose();
                    return null;
                });
            }
        }
    }

    @Test
    void failedSourceCanRecoverWithoutRebuildingWall(@TempDir Path directory) throws Exception
    {
        assertTrue(VlcSupport.ensureAvailable(), VlcSupport::status);
        Path clip = directory.resolve("missing.y4m");
        var camera = new CameraDevice("id", "Offline", "localhost", 554, "", "",
                "/sub", "/main", false, false, 0);
        try (VlcRuntime runtime = new VlcRuntime())
        {
            var tile = onFx(() -> new VlcCameraTile(camera, true, runtime, clip.toUri().toString()));
            try
            {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!onFx(() -> status(tile).getText().startsWith("Disconnected")))
                {
                    assertTrue(System.nanoTime() < deadline, "Failed playback did not report a disconnect");
                    Thread.sleep(25);
                }
                generateClip(clip);
                onFx(() -> {
                    assertTrue(status(tile).isVisible());
                    assertNull(view(tile).getImage());
                    tile.reconnect();
                    return null;
                });
                awaitChangingPixels(List.of(tile));
                assertFalse(onFx(() -> status(tile).isVisible()));
            }
            finally
            {
                onFx(() -> {
                    tile.dispose();
                    return null;
                });
            }
        }
    }

    private static Label status(VlcCameraTile tile)
    {
        return tile.getChildren().stream().filter(Label.class::isInstance)
                .map(Label.class::cast).findFirst().orElseThrow();
    }

    private static ImageView view(VlcCameraTile tile)
    {
        return (ImageView) tile.getChildren().getFirst();
    }

    private static void awaitChangingPixels(List<VlcCameraTile> tiles) throws Exception
    {
        int[] seen = new int[tiles.size()];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadline)
        {
            boolean complete = onFx(() -> {
                for (int i = 0; i < tiles.size(); i++)
                {
                    var image = view(tiles.get(i)).getImage();
                    if (image != null)
                    {
                        assertEquals(160, image.getWidth());
                        // VLC's H.264 decoder can give RV32 two padding rows on Windows.
                        assertTrue(image.getHeight() == 96 || image.getHeight() == 98, "Height " + image.getHeight());
                        Color pixel = image.getPixelReader().getColor(80, 48);
                        if (pixel.getOpacity() > 0.95 && pixel.getBrightness() > 0.85)
                        {
                            seen[i] |= 1;
                        }
                        if (pixel.getOpacity() > 0.95 && pixel.getBrightness() < 0.15)
                        {
                            seen[i] |= 2;
                        }
                    }
                }
                return Arrays.stream(seen).allMatch(mask -> mask == 3);
            });
            if (complete)
            {
                return;
            }
            Thread.sleep(25);
        }
        fail("Timed out waiting for black and white frames on all tiles: " + Arrays.toString(seen));
    }

    // YUV4MPEG2 needs no external encoder or private camera footage.
    private static void generateClip(Path path) throws IOException
    {
        try (var output = Files.newOutputStream(path))
        {
            output.write("YUV4MPEG2 W160 H96 F20:1 Ip A1:1 C420jpeg\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] frame = new byte[160 * 96 * 3 / 2];
            Arrays.fill(frame, (byte) 128);
            for (int i = 0; i < 100; i++)
            {
                Arrays.fill(frame, 0, 160 * 96, (byte) ((i / 6) % 2 == 0 ? 235 : 16));
                output.write("FRAME\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                output.write(frame);
            }
        }
    }
}
