package com.barnwatch9000.db;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

public final class Database
{
    private static final String DATA_DIR = "data";
    private static final String DATA_DIR_ENV = "BARNWATCH9000_DATA_DIR";
    private static final String DB_FILE = "barnwatch9000.db";

    private Database()
    {
    }

    public static Path dataDirectory()
    {
        String configuredDirectory = System.getenv(DATA_DIR_ENV);
        return configuredDirectory == null || configuredDirectory.isBlank()
                ? Path.of(DATA_DIR)
                : Path.of(configuredDirectory);
    }

    public static Connection open() throws SQLException
    {
        return open(dataDirectory());
    }

    static Connection open(Path dataDirectory) throws SQLException
    {
        Path normalizedDirectory = dataDirectory.toAbsolutePath().normalize();
        ensureDataDir(normalizedDirectory);
        Path databasePath = normalizedDirectory.resolve(DB_FILE);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
        try (Statement stmt = connection.createStatement())
        {
            stmt.execute("PRAGMA foreign_keys = ON");
        }
        catch (SQLException ex)
        {
            connection.close();
            throw ex;
        }
        return connection;
    }

    public static void initialize(Connection connection) throws SQLException
    {
        try (Statement stmt = connection.createStatement())
        {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS camera_devices (
                        id TEXT PRIMARY KEY,
                        name TEXT NOT NULL,
                        host TEXT NOT NULL,
                        port INTEGER NOT NULL,
                        username TEXT NOT NULL,
                        password TEXT NOT NULL,
                        sub_path TEXT NOT NULL,
                        main_path TEXT NOT NULL,
                        ptz_capable INTEGER NOT NULL DEFAULT 0,
                        optical_zoom_capable INTEGER NOT NULL DEFAULT 0,
                        sort_order INTEGER NOT NULL
                    )
                    """);

            addColumnIfMissing(stmt, "camera_devices", "ptz_capable", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(stmt, "camera_devices", "optical_zoom_capable", "INTEGER NOT NULL DEFAULT 0");

            stmt.execute("""
                    CREATE INDEX IF NOT EXISTS idx_camera_devices_sort
                    ON camera_devices(sort_order, name)
                    """);

            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS app_settings (
                        setting_key TEXT PRIMARY KEY,
                        setting_value TEXT NOT NULL
                    )
                    """);
        }
    }

    private static void ensureDataDir(Path dataDirectory) throws SQLException
    {
        try
        {
            Files.createDirectories(dataDirectory);
        }
        catch (IOException e)
        {
            throw new SQLException("Failed to create data directory " + dataDirectory, e);
        }
    }

    private static void addColumnIfMissing(Statement stmt, String tableName, String columnName, String columnDefinition) throws SQLException
    {
        boolean exists = false;
        try (var rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")"))
        {
            while (rs.next())
            {
                if (columnName.equalsIgnoreCase(rs.getString("name")))
                {
                    exists = true;
                    break;
                }
            }
        }

        if (!exists)
        {
            stmt.execute("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + columnDefinition);
        }
    }
}
