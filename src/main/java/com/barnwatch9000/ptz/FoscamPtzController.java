package com.barnwatch9000.ptz;

import com.barnwatch9000.AppLog;
import com.barnwatch9000.model.CameraDevice;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class FoscamPtzController
{
    private static final Pattern XML_NAME_PATTERN = Pattern.compile("<name>([^<]+)</name>", Pattern.CASE_INSENSITIVE);
    private static final Pattern XML_POINT_PATTERN = Pattern.compile("<point\\d+>([^<]*)</point\\d+>", Pattern.CASE_INSENSITIVE);
    private static final Pattern JSON_NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Map<Axis, Motion> MOTIONS = new HashMap<>();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private FoscamPtzController()
    {
    }

    public static void move(CameraDevice device, Direction direction)
    {
        if (!device.ptzCapable() || direction == Direction.NONE)
        {
            return;
        }
        motion(device, false, direction.command());
    }

    public static void stop(CameraDevice device)
    {
        if (!device.ptzCapable())
        {
            return;
        }
        motion(device, false, null);
    }

    public static void reset(CameraDevice device)
    {
        if (!device.ptzCapable())
        {
            return;
        }
        send(device, "ptzReset", null);
    }

    public static void startZoom(CameraDevice device, boolean zoomIn)
    {
        if (!device.opticalZoomCapable())
        {
            return;
        }
        motion(device, true, zoomIn ? "zoomIn" : "zoomOut");
    }

    public static void stopZoom(CameraDevice device)
    {
        if (!device.opticalZoomCapable())
        {
            return;
        }
        motion(device, true, null);
    }

    public static CompletableFuture<List<String>> fetchPresets(CameraDevice device)
    {
        if (!device.ptzCapable())
        {
            return CompletableFuture.completedFuture(List.of());
        }

        return request(device, "getPTZPresetPointList", null,
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(), 64 * 1024))
                .thenApply(FoscamPtzController::parsePresetNames)
                .exceptionally(throwable -> {
                    logFailure(device, "getPTZPresetPointList", throwable);
                    return List.of();
                });
    }

    public static void goToPreset(CameraDevice device, String presetName)
    {
        if (!device.ptzCapable() || presetName == null || presetName.isBlank())
        {
            return;
        }
        send(device, "ptzGotoPresetPoint", "name=" + encode(presetName));
    }

    private record Axis(CameraDevice device, boolean zoom) {}

    // One request in flight per axis. Supersede unsent direction changes and
    // preserve a release even when the next gesture starts before it completes.
    private static final class Motion
    {
        boolean stopPending;
        String next;
    }

    private static synchronized void motion(CameraDevice device, boolean zoom, String command)
    {
        Axis axis = new Axis(device, zoom);
        Motion current = MOTIONS.get(axis);
        if (current == null)
        {
            current = new Motion();
            MOTIONS.put(axis, current);
        }
        else
        {
            if (command == null)
            {
                current.stopPending = true;
            }
            current.next = command;
            return;
        }
        issue(axis, command);
    }

    private static void issue(Axis axis, String command)
    {
        String stop = axis.zoom() ? "zoomStop" : "ptzStopRun";
        send(axis.device(), command == null ? stop : command, null)
                .whenComplete((ignored, failure) -> advance(axis));
    }

    private static synchronized void advance(Axis axis)
    {
        Motion current = MOTIONS.get(axis);
        if (current.stopPending)
        {
            current.stopPending = false;
            issue(axis, null);
        }
        else if (current.next != null)
        {
            String next = current.next;
            current.next = null;
            issue(axis, next);
        }
        else
        {
            MOTIONS.remove(axis);
            FoscamPtzController.class.notifyAll();
        }
    }

    public static synchronized void awaitStops()
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(7).toNanos();
        try
        {
            while (!MOTIONS.isEmpty())
            {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                {
                    AppLog.info("Timed out waiting for PTZ commands during shutdown");
                    break;
                }
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(FoscamPtzController.class, remaining);
            }
        }
        catch (InterruptedException ex)
        {
            Thread.currentThread().interrupt();
        }
    }

    private static CompletableFuture<Void> send(CameraDevice device, String command, String extraQuery)
    {
        return request(device, command, extraQuery, HttpResponse.BodyHandlers.discarding())
                .exceptionally(failure -> {
                    logFailure(device, command, failure);
                    return null;
                });
    }

    private static void logFailure(CameraDevice device, String command, Throwable failure)
    {
        // HTTP and URI exceptions may include the CGI URL, including its password.
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        AppLog.info("PTZ " + command + " failed for " + device.name() + " (" + cause.getClass().getSimpleName() + ")");
    }

    private static <T> CompletableFuture<T> request(CameraDevice device, String command, String extraQuery,
                                                     HttpResponse.BodyHandler<T> handler)
    {
        if (!CameraDevice.validHost(device.host()))
        {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid camera host"));
        }
        try
        {
            String uri = device.controlBaseUrl()
                    + "?cmd=" + encode(command)
                    + "&usr=" + encode(device.username())
                    + "&pwd=" + encode(device.password())
                    + (extraQuery == null ? "" : "&" + extraQuery);
            HttpRequest request = HttpRequest.newBuilder(URI.create(uri))
                    .GET()
                    .timeout(Duration.ofSeconds(3))
                    .build();
            return HTTP.sendAsync(request, handler).thenApply(response -> {
                if (response.statusCode() / 100 != 2)
                {
                    throw new IllegalStateException("HTTP " + response.statusCode());
                }
                return response.body();
            });
        }
        catch (IllegalArgumentException ex)
        {
            return CompletableFuture.failedFuture(ex);
        }
    }

    static List<String> parsePresetNames(String body)
    {
        if (body == null || body.isBlank())
        {
            return List.of();
        }

        LinkedHashSet<String> names = new LinkedHashSet<>();
        collectMatches(XML_NAME_PATTERN.matcher(body), names);
        collectMatches(XML_POINT_PATTERN.matcher(body), names);
        collectMatches(JSON_NAME_PATTERN.matcher(body), names);
        return new ArrayList<>(names);
    }

    private static void collectMatches(Matcher matcher, LinkedHashSet<String> names)
    {
        while (matcher.find())
        {
            String value = matcher.group(1);
            if (value == null)
            {
                continue;
            }
            String trimmed = value.trim();
            if (!trimmed.isEmpty())
            {
                names.add(trimmed);
            }
        }
    }

    private static String encode(String value)
    {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    public enum Direction
    {
        LEFT("ptzMoveLeft"),
        RIGHT("ptzMoveRight"),
        UP("ptzMoveUp"),
        DOWN("ptzMoveDown"),
        NONE("");

        private final String command;

        Direction(String command)
        {
            this.command = command;
        }

        public String command()
        {
            return command;
        }
    }
}
