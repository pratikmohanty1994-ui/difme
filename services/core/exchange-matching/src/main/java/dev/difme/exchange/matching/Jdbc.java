package dev.difme.exchange.matching;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** Opens a connection. With "service=" in the URL the driver reads user and password from PGSERVICEFILE, each time: they change every 15 minutes (ADR-001). */
public final class Jdbc {
    private Jdbc() { }

    public static Connection open(String url, String user, String password) throws SQLException {
        return url.contains("service=") ? DriverManager.getConnection(url) : DriverManager.getConnection(url, user, password);
    }
}
