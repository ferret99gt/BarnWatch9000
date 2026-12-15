package com.barnwatch9000.player;

import org.junit.jupiter.api.Test;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VideoFramesTest
{
    private final AtomicInteger requests = new AtomicInteger();
    private final VideoFrames frames = new VideoFrames(requests::incrementAndGet);
    private final BufferFormat format = frames.getBufferFormat(4, 2);
    private final ByteBuffer source = ByteBuffer.allocateDirect(32);
    private final ByteBuffer target = ByteBuffer.allocateDirect(32);

    @Test
    void slowUiGetsOneNotificationAndTheLatestFrame()
    {
        for (int i = 1; i <= 1000; i++)
        {
            frames.lock(null);
            source.putInt(0, i).putInt(28, -i);
            frames.unlock(null);
            display(source, format);
        }
        assertEquals(1, requests.get());
        assertSame(format, frames.beginUpdate());
        assertTrue(frames.copyTo(format, target));
        assertEquals(1000, target.getInt(0));
        assertEquals(-1000, target.getInt(28));
        assertEquals(0, source.position());
        assertEquals(0, target.position());
        assertFalse(frames.copyTo(format, target));
        display(source, format);
        assertEquals(2, requests.get());
    }

    @Test
    void nativeWriterCanStartBetweenNotificationAndFxCopy() throws Exception
    {
        display(source, format);
        assertSame(format, frames.beginUpdate());
        CountDownLatch halfWritten = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor())
        {
            var producer = executor.submit(() -> {
                frames.lock(null);
                source.putInt(0, 55);
                halfWritten.countDown();
                assertTrue(resume.await(3, TimeUnit.SECONDS));
                source.putInt(28, 55);
                frames.unlock(null);
                display(source, format);
                return null;
            });
            assertTrue(halfWritten.await(3, TimeUnit.SECONDS));
            assertFalse(frames.copyTo(format, target));
            assertEquals(0, target.getInt(0));
            resume.countDown();
            producer.get(3, TimeUnit.SECONDS);
            assertEquals(2, requests.get());
            assertTrue(frames.copyTo(frames.beginUpdate(), target));
            assertEquals(55, target.getInt(0));
            assertEquals(55, target.getInt(28));
        }
    }

    @Test
    void sameByteCountDoesNotMakeAnOldResolutionValid()
    {
        display(source, format);
        BufferFormat changed = frames.getBufferFormat(2, 4);
        display(source, format);
        assertNull(frames.beginUpdate());
        display(source, changed);
        assertFalse(frames.copyTo(format, target));
        assertTrue(frames.copyTo(frames.beginUpdate(), target));
    }

    @Test
    void rejectsIncompleteBuffersAndCancelsPendingWorkOnDisposal()
    {
        display(ByteBuffer.allocate(31), format);
        display(null, format);
        assertEquals(0, requests.get());
        display(source, format);
        frames.close();
        assertNull(frames.beginUpdate());
        assertFalse(frames.copyTo(format, target));
        display(source, format);
        assertEquals(1, requests.get());
    }

    private void display(ByteBuffer data, BufferFormat type)
    {
        frames.display(null, new ByteBuffer[]{data}, type, type.getWidth(), type.getHeight());
    }
}
