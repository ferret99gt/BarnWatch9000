package com.barnwatch9000.model;

import java.net.Inet6Address;
import java.util.ArrayList;
import java.util.List;

public record CameraDevice(
        String id,
        String name,
        String host,
        int port,
        String username,
        String password,
        String subPath,
        String mainPath,
        boolean ptzCapable,
        boolean opticalZoomCapable,
        int sortOrder)
{
    public static boolean validHost(String value)
    {
        if (value == null || value.isBlank())
        {
            return false;
        }
        String name = value.trim();
        if (name.indexOf(':') < 0)
        {
            return name.matches("[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*\\.?");
        }
        try
        {
            Inet6Address.ofLiteral(name);
            return true;
        }
        catch (IllegalArgumentException ex)
        {
            return false;
        }
    }

    private String urlHost()
    {
        String value = host.trim();
        return value.contains(":") && !value.startsWith("[") ? "[" + value + "]" : value;
    }

    public String streamUrl(boolean mainStream)
    {
        String path = sanitizePath(mainStream ? mainPath : subPath);
        return "rtsp://" + urlHost() + ":" + port + path;
    }

    public String[] vlcOptions()
    {
        List<String> options = new ArrayList<>();

        if (!username.isBlank())
        {
            options.add(":rtsp-user=" + username);
        }
        if (!password.isBlank())
        {
            options.add(":rtsp-pwd=" + password);
        }

        return options.toArray(String[]::new);
    }

    public CameraDevice withSortOrder(int newSortOrder)
    {
        return new CameraDevice(id, name, host, port, username, password, subPath, mainPath, ptzCapable, opticalZoomCapable, newSortOrder);
    }

    public String controlBaseUrl()
    {
        return "http://" + urlHost() + ":" + port + "/cgi-bin/CGIProxy.fcgi";
    }

    private static String sanitizePath(String raw)
    {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty())
        {
            return "/videoSub";
        }
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    @Override
    public String toString()
    {
        return name;
    }
}
