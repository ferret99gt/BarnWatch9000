package com.barnwatch9000.player;

import com.barnwatch9000.AppLog;
import com.barnwatch9000.model.CameraDevice;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import uk.co.caprica.vlcj.player.base.MediaPlayer;
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter;
import uk.co.caprica.vlcj.player.embedded.EmbeddedMediaPlayer;
import uk.co.caprica.vlcj.player.embedded.videosurface.callback.BufferFormat;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class VlcCameraTile extends StackPane
{
    private final CameraDevice device;
    private final boolean mainStream;
    private final VlcRuntime vlcRuntime;
    private final Region inputLayer = new Region();
    private final ImageView imageView = new ImageView();
    private final Label status = new Label();
    private final AtomicBoolean disposed = new AtomicBoolean();
    private final String mediaUrl;
    private EmbeddedMediaPlayer mediaPlayer;
    private volatile VideoFrames frames;
    private PixelBuffer<ByteBuffer> pixels;
    private long lastFrameTime;
    private boolean stalled;
    private double zoomFactor = 1.0;
    private double translateX;
    private double translateY;
    private double panAnchorSceneX;
    private double panAnchorSceneY;
    private double panAnchorTranslateX;
    private double panAnchorTranslateY;

    public VlcCameraTile(CameraDevice device, boolean mainStream, VlcRuntime vlcRuntime)
    {
        this(device, mainStream, vlcRuntime, device.streamUrl(mainStream));
    }

    VlcCameraTile(CameraDevice device, boolean mainStream, VlcRuntime vlcRuntime, String mediaUrl)
    {
        this.mediaUrl = mediaUrl;
        this.device = device;
        this.mainStream = mainStream;
        this.vlcRuntime = vlcRuntime;

        setStyle("-fx-background-color: #080808; -fx-border-color: rgba(255,255,255,0.12); -fx-border-width: 1;");
        setMinSize(120, 90);

        Rectangle clip = new Rectangle();
        clip.widthProperty().bind(widthProperty());
        clip.heightProperty().bind(heightProperty());
        setClip(clip);

        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.fitWidthProperty().bind(widthProperty());
        imageView.fitHeightProperty().bind(heightProperty());

        Label nameLabel = new Label(device.name());
        nameLabel.setTextFill(Color.WHITE);
        nameLabel.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.9), 8, 0.6, 0, 1);");
        nameLabel.setMouseTransparent(true);

        Label modeLabel = new Label(mainStream ? "Main stream" : "Sub stream");
        modeLabel.setTextFill(Color.web("#c7d2da"));
        modeLabel.setStyle("-fx-font-size: 11px; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.9), 8, 0.6, 0, 1);");
        modeLabel.setMouseTransparent(true);

        Region labelSpacer = new Region();
        HBox.setHgrow(labelSpacer, javafx.scene.layout.Priority.ALWAYS);

        HBox overlay = new HBox(10, nameLabel, labelSpacer, modeLabel);
        overlay.setPadding(new Insets(0, 12, 8, 12));
        overlay.setAlignment(Pos.CENTER_LEFT);
        overlay.setMouseTransparent(true);
        overlay.setMaxWidth(Double.MAX_VALUE);
        overlay.setMaxHeight(Region.USE_PREF_SIZE);

        BorderPane overlayLayer = new BorderPane();
        overlayLayer.setPickOnBounds(false);
        overlayLayer.setMouseTransparent(true);
        overlayLayer.setBottom(overlay);

        inputLayer.setStyle("-fx-background-color: transparent;");
        inputLayer.prefWidthProperty().bind(widthProperty());
        inputLayer.prefHeightProperty().bind(heightProperty());
        inputLayer.setOnScroll(event -> {
            double delta = event.getDeltaY() > 0 ? 0.12 : -0.12;
            zoomFactor = clamp(zoomFactor + delta, 1.0, 2.5);
            applyZoomState();
            event.consume();
        });

        status.setStyle("-fx-text-fill: white; -fx-background-color: #000b; -fx-padding: 6px;");
        status.setMouseTransparent(true);
        status.setText(vlcRuntime == null ? "VLC unavailable" : "Connecting…");
        getChildren().addAll(imageView, overlayLayer, status, inputLayer);

        if (!CameraDevice.validHost(device.host()))
        {
            status.setText("Invalid host · Edit this camera in Devices");
        }
        else if (vlcRuntime != null)
        {
            connect();
        }
    }

    public void checkForStall(long now)
    {
        if (lastFrameTime != 0 && now - lastFrameTime > 5_000_000_000L && !stalled)
        {
            stalled = true;
            status.setText("No new frames · Right-click to reconnect");
            status.setVisible(true);
        }
    }

    public Region interactionLayer()
    {
        return inputLayer;
    }

    public CameraDevice device()
    {
        return device;
    }

    public boolean mainStream()
    {
        return mainStream;
    }

    public void dispose()
    {
        if (!disposed.compareAndSet(false, true))
        {
            return;
        }

        clearVideo();
        if (vlcRuntime != null)
        {
            vlcRuntime.execute("release player for " + device.name(), this::releasePlayer);
        }
    }

    private static double clamp(double value, double min, double max)
    {
        return Math.max(min, Math.min(max, value));
    }

    public boolean isZoomed()
    {
        return zoomFactor > 1.001;
    }

    public void beginPan(double sceneX, double sceneY)
    {
        panAnchorSceneX = sceneX;
        panAnchorSceneY = sceneY;
        panAnchorTranslateX = translateX;
        panAnchorTranslateY = translateY;
    }

    public void panTo(double sceneX, double sceneY)
    {
        double deltaX = sceneX - panAnchorSceneX;
        double deltaY = sceneY - panAnchorSceneY;
        translateX = clamp(panAnchorTranslateX + deltaX, -maxPanX(), maxPanX());
        translateY = clamp(panAnchorTranslateY + deltaY, -maxPanY(), maxPanY());
        applyZoomState();
    }

    public void endPan()
    {
        panAnchorSceneX = 0;
        panAnchorSceneY = 0;
        panAnchorTranslateX = translateX;
        panAnchorTranslateY = translateY;
    }

    public void reconnect()
    {
        if (disposed.get() || vlcRuntime == null || !CameraDevice.validHost(device.host()))
        {
            return;
        }

        clearVideo();
        status.setText("Reconnecting…");
        status.setVisible(true);
        connect();
    }

    private void clearVideo()
    {
        if (frames != null)
        {
            frames.close();
            frames = null;
        }
        imageView.setImage(null);
        pixels = null;
        lastFrameTime = 0;
        stalled = false;
    }

    private void connect()
    {
        VideoFrames session = new VideoFrames(() -> Platform.runLater(this::publishLatestFrame));
        frames = session;
        lastFrameTime = System.nanoTime();
        vlcRuntime.execute("connect " + device.name(), () -> {
            if (frames != session)
            {
                return;
            }
            try
            {
                releasePlayer();
                if (frames != session)
                {
                    return;
                }
                mediaPlayer = vlcRuntime.newMediaPlayer();
                mediaPlayer.videoSurface().set(vlcRuntime.newVideoSurface(session, session));
                mediaPlayer.events().addMediaPlayerEventListener(new MediaPlayerEventAdapter()
                {
                    @Override
                    public void error(MediaPlayer player)
                    {
                        disconnected(session);
                    }

                    @Override
                    public void finished(MediaPlayer player)
                    {
                        disconnected(session);
                    }
                });
                if (frames == session && !mediaPlayer.media().play(mediaUrl, device.vlcOptions()))
                {
                    disconnected(session);
                }
            }
            catch (RuntimeException | LinkageError ex)
            {
                disconnected(session);
                AppLog.error("Failed to start playback for " + device.name(), ex);
            }
        });
    }

    private void disconnected(VideoFrames session)
    {
        Platform.runLater(() -> {
            if (frames == session)
            {
                clearVideo();
                status.setText("Disconnected · Right-click to reconnect");
                status.setVisible(true);
                vlcRuntime.execute("release disconnected player", this::releasePlayer);
            }
        });
    }

    private void releasePlayer()
    {
        EmbeddedMediaPlayer playerToRelease = mediaPlayer;
        mediaPlayer = null;
        if (playerToRelease == null)
        {
            return;
        }

        try
        {
            playerToRelease.controls().stop();
        }
        catch (RuntimeException ex)
        {
            AppLog.error("Failed to stop VLC player during tile disposal for " + device.name(), ex);
        }
        finally
        {
            playerToRelease.release();
        }
    }

    private void publishLatestFrame()
    {
        VideoFrames session = frames;
        if (session == null)
        {
            return;
        }
        BufferFormat format = session.beginUpdate();
        if (format == null)
        {
            return;
        }
        int width = format.getWidth();
        int height = format.getHeight();
        if (pixels == null || pixels.getWidth() != width || pixels.getHeight() != height)
        {
            ByteBuffer buffer = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(width, height), 4));
            pixels = new PixelBuffer<>(width, height, buffer, PixelFormat.getByteBgraPreInstance());
            imageView.setImage(new WritableImage(pixels));
        }
        pixels.updateBuffer(target -> {
            if (session.copyTo(format, target.getBuffer()))
            {
                lastFrameTime = System.nanoTime();
                stalled = false;
                status.setVisible(false);
            }
            return null;
        });
    }

    private void applyZoomState()
    {
        imageView.setScaleX(zoomFactor);
        imageView.setScaleY(zoomFactor);
        if (!isZoomed())
        {
            translateX = 0;
            translateY = 0;
        }
        else
        {
            translateX = clamp(translateX, -maxPanX(), maxPanX());
            translateY = clamp(translateY, -maxPanY(), maxPanY());
        }
        imageView.setTranslateX(translateX);
        imageView.setTranslateY(translateY);
    }

    private double maxPanX()
    {
        return Math.max(0, (getWidth() * (zoomFactor - 1.0)) / 2.0);
    }

    private double maxPanY()
    {
        return Math.max(0, (getHeight() * (zoomFactor - 1.0)) / 2.0);
    }
}
