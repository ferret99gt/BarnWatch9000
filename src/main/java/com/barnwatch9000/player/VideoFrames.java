package com.barnwatch9000.player;

import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormatCallback;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.RenderCallback;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.format.RV32BufferFormat;

import java.nio.ByteBuffer;

/** One VLCJ surface, one pending frame and at most one queued FX notification. */
final class VideoFrames implements BufferFormatCallback, RenderCallback
{
    private final Runnable schedule;
    private BufferFormat format;
    private int frameBytes;
    private ByteBuffer pending;
    private boolean scheduled;
    private boolean closed;

    VideoFrames(Runnable schedule)
    {
        this.schedule = schedule;
    }

    @Override
    public synchronized BufferFormat getBufferFormat(int width, int height)
    {
        pending = null;
        frameBytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        format = new RV32BufferFormat(width, height);
        return format;
    }

    @Override
    public void newFormatSize(int width, int height, int displayWidth, int displayHeight)
    {
        // RV32 uses the negotiated buffer dimensions.
    }

    @Override
    public void allocatedBuffers(ByteBuffer[] buffers)
    {
        // Only display() makes the contents readable.
    }

    @Override
    public synchronized void lock(MediaPlayer player)
    {
        // VLCJ 4.12.1 allocates a direct Java buffer per plane. VLC calls lock BEFORE
        // overwriting it. Wait only for an in-progress copy, then invalidate the old
        // frame. Never keep a Java lock across separate native callbacks.
        pending = null;
    }

    @Override
    public void unlock(MediaPlayer player)
    {
        // VLC has finished writing, but the frame may not be due for display yet.
    }

    @Override
    public void display(MediaPlayer player, ByteBuffer[] buffers, BufferFormat source,
                        int displayWidth, int displayHeight)
    {
        synchronized (this)
        {
            if (closed || source == null || source != format || buffers == null || buffers.length == 0
                    || buffers[0] == null || buffers[0].limit() < frameBytes)
            {
                return;
            }
            pending = buffers[0];
            if (scheduled)
            {
                return;
            }
            scheduled = true;
        }
        schedule.run();
    }

    synchronized BufferFormat beginUpdate()
    {
        scheduled = false;
        return pending == null ? null : format;
    }

    synchronized boolean copyTo(BufferFormat expected, ByteBuffer destination)
    {
        if (pending == null || format != expected)
        {
            return false;
        }
        destination.put(0, pending, 0, frameBytes);
        pending = null;
        return true;
    }

    synchronized void close()
    {
        closed = true;
        pending = null;
    }
}
