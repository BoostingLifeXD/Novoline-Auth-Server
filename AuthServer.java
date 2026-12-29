import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 极简验证服务：给 Novoline 客户端的 GuiLogin 用。
 *
 * 接口：
 *   GET /auth/verify?username=NAME&uid=UID
 *   -> 200 {"ok":true}   当 users 表里该 username 的 uid 与传入一致
 *   -> 200 {"ok":false}  否则（用户名不存在 / uid 不匹配 / 参数缺失）
 *
 * 需要：
 *   - JDK 8+
 *   - mysql-connector-j-8.0.33.jar（或任何 MySQL/MariaDB JDBC 驱动）放在 classpath 上
 *   - MariaDB 里建好 users 表（见 schema.sql）
 *
 * 运行（把下面常量改成你的库的信息）：
 *   javac AuthServer.java
 *   java -cp ".;mysql-connector-j-8.0.33.jar" AuthServer
 */
public final class AuthServer {

    /* === 数据库连接信息（从环境变量读取，不要把密码写进代码） === */
    private static final String DB_HOST = env("NOVOLINE_DB_HOST", "127.0.0.1");
    private static final String DB_PORT = env("NOVOLINE_DB_PORT", "3306");
    private static final String DB_NAME = env("NOVOLINE_DB_NAME", "novoline");
    private static final String DB_USER = env("NOVOLINE_DB_USER", "root");
    private static final String DB_PASS = env("NOVOLINE_DB_PASS", "CHANGE_ME");

    /** 监听端口（要和客户端 UserAuth.BASE_URL 里的端口一致） */
    private static final int PORT = 8080;

    private static final String JDBC_URL = "jdbc:mysql://" + DB_HOST + ":" + DB_PORT + "/" + DB_NAME
            + "?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true";

    /** @return the environment variable, or {@code fallback} when it is not set. */
    private static String env(String name, String fallback) {
        final String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    public static void main(String[] args) throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");

        final HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/auth/verify", AuthServer::handleVerify);
        server.createContext("/auth/roster", AuthServer::handleRoster);
        server.createContext("/irc/send", AuthServer::handleIrcSend);
        server.createContext("/irc/poll", AuthServer::handleIrcPoll);
        server.start();

        System.out.println("novoline auth server listening on :" + PORT);
    }

    private static void handleVerify(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"ok\":false}");
                return;
            }

            final String query = exchange.getRequestURI().getRawQuery();
            final String username = param(query, "username");
            final String uid = param(query, "uid");
            final String hwid = param(query, "hwid");
            final String mcName = param(query, "mc");

            if (username == null || username.isEmpty() || uid == null || uid.isEmpty()) {
                respond(exchange, 200, "{\"ok\":false}");
                return;
            }

            final String result = checkUser(username, uid, hwid, mcName);
            respond(exchange, 200, result);
        } catch (Throwable t) {
            t.printStackTrace();
            respond(exchange, 500, "{\"ok\":false,\"error\":\"" + escape(String.valueOf(t)) + "\"}");
        }
    }

    /** Returns the player-name -> username roster used to show {@code Name (username)} everywhere. */
    private static void handleRoster(HttpExchange exchange) throws IOException {
        try {
            final StringBuilder json = new StringBuilder("{\"users\":[");

            try (Connection connection = DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASS);
                 PreparedStatement statement = connection.prepareStatement(
                         "SELECT mc_name, username, role FROM users WHERE mc_name IS NOT NULL AND mc_name <> ''");
                 ResultSet resultSet = statement.executeQuery()) {
                boolean first = true;

                while (resultSet.next()) {
                    final String mc = resultSet.getString(1);
                    final String username = resultSet.getString(2);
                    final String role = resultSet.getString(3);

                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    json.append("{\"mc\":\"").append(escape(mc)).append("\",\"username\":\"")
                            .append(escape(username)).append("\",\"role\":\"")
                            .append(escape(role == null || role.isEmpty() ? "Default" : role)).append("\"}");
                }
            }

            json.append("]}");
            respond(exchange, 200, json.toString());
        } catch (Throwable t) {
            t.printStackTrace();
            respond(exchange, 500, "{\"users\":[],\"error\":\"" + escape(String.valueOf(t)) + "\"}");
        }
    }

    /** Stores one IRC message sent with {@code .irc <text>}. */
    private static void handleIrcSend(HttpExchange exchange) throws IOException {
        try {
            final String query = exchange.getRequestURI().getRawQuery();
            final String username = param(query, "username");
            final String mc = param(query, "mc");
            final String text = param(query, "text");

            if (text == null || text.trim().isEmpty()) {
                respond(exchange, 200, "{\"ok\":false}");
                return;
            }

            try (Connection connection = DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASS);
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO irc_messages (username, mc_name, text, ts) VALUES (?, ?, ?, ?)")) {
                statement.setString(1, username == null ? "" : username);
                statement.setString(2, mc == null ? "" : mc);
                statement.setString(3, text.length() > 512 ? text.substring(0, 512) : text);
                statement.setLong(4, System.currentTimeMillis());
                statement.executeUpdate();
            }

            respond(exchange, 200, "{\"ok\":true}");
        } catch (Throwable t) {
            t.printStackTrace();
            respond(exchange, 500, "{\"ok\":false,\"error\":\"" + escape(String.valueOf(t)) + "\"}");
        }
    }

    /** Returns IRC messages newer than {@code since} (id > since). */
    private static void handleIrcPoll(HttpExchange exchange) throws IOException {
        try {
            final String sinceParam = param(exchange.getRequestURI().getRawQuery(), "since");
            final int since;

            try {
                since = sinceParam == null ? 0 : Integer.parseInt(sinceParam);
            } catch (NumberFormatException e) {
                respond(exchange, 200, "{\"messages\":[]}");
                return;
            }

            final StringBuilder json = new StringBuilder("{\"messages\":[");

            try (Connection connection = DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASS);
                 PreparedStatement statement = connection.prepareStatement(
                         "SELECT m.id, m.username, m.text, u.role FROM irc_messages m " +
                                 "LEFT JOIN users u ON u.username = m.username " +
                                 "WHERE m.id > ? ORDER BY m.id LIMIT 50")) {
                statement.setInt(1, since);

                try (ResultSet resultSet = statement.executeQuery()) {
                    boolean first = true;

                    while (resultSet.next()) {
                        final String role = resultSet.getString(4);

                        if (!first) {
                            json.append(',');
                        }
                        first = false;
                        json.append("{\"id\":").append(resultSet.getInt(1))
                                .append(",\"username\":\"").append(escape(resultSet.getString(2)))
                                .append("\",\"role\":\"").append(escape(role == null || role.isEmpty() ? "Default" : role))
                                .append("\",\"text\":\"").append(escape(resultSet.getString(3)))
                                .append("\"}");
                    }
                }
            }

            json.append("]}");
            respond(exchange, 200, json.toString());
        } catch (Throwable t) {
            t.printStackTrace();
            respond(exchange, 500, "{\"messages\":[],\"error\":\"" + escape(String.valueOf(t)) + "\"}");
        }
    }

    /**
     * @return JSON for the verify response. The stored {@code hwid} is bound on the
     *         first successful login and must match on later logins.
     */
    private static String checkUser(String username, String uid, String hwid, String mcName) throws SQLException {
        final String selectSql = "SELECT uid, hwid, role FROM users WHERE username = ? LIMIT 1";

        try (Connection connection = DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASS);
             PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setString(1, username);

            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return "{\"ok\":false,\"reason\":\"no_user\"}";
                }

                final String storedUid = resultSet.getString(1);

                if (storedUid == null || !storedUid.equals(uid)) {
                    return "{\"ok\":false,\"reason\":\"bad_uid\"}";
                }

                final String storedHwid = resultSet.getString(2);
                final String role = resultSet.getString(3);
                final String roleJson = escape(role == null || role.isEmpty() ? "Default" : role);

                if (storedHwid == null || storedHwid.isEmpty()) {
                    // First login for this user: bind the machine.
                    if (hwid != null && !hwid.isEmpty()) {
                        final String updateSql = "UPDATE users SET hwid = ? WHERE username = ?";

                        try (PreparedStatement update = connection.prepareStatement(updateSql)) {
                            update.setString(1, hwid);
                            update.setString(2, username);
                            update.executeUpdate();
                        }
                    }

                    storeMcName(connection, username, mcName);
                    return "{\"ok\":true,\"role\":\"" + roleJson + "\"}";
                }

                if (hwid != null && !hwid.isEmpty() && storedHwid.equals(hwid)) {
                    storeMcName(connection, username, mcName);
                    return "{\"ok\":true,\"role\":\"" + roleJson + "\"}";
                }

                return "{\"ok\":false,\"reason\":\"hwid_mismatch\"}";
            }
        }
    }

    /**
     * Remembers the Minecraft account name for the roster (only when provided).
     * A Minecraft name maps to one client user at a time: the mapping is moved to
     * the user that logged in most recently.
     */
    private static void storeMcName(Connection connection, String username, String mcName) throws SQLException {
        if (mcName == null || mcName.isEmpty()) {
            return;
        }

        // Release the name from any previous owner, so it never points at two users.
        try (PreparedStatement clear = connection.prepareStatement(
                "UPDATE users SET mc_name = NULL WHERE mc_name = ? AND username <> ?")) {
            clear.setString(1, mcName);
            clear.setString(2, username);
            clear.executeUpdate();
        }

        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE users SET mc_name = ? WHERE username = ?")) {
            update.setString(1, mcName);
            update.setString(2, username);
            update.executeUpdate();
        }
    }

    /** Reads a query-string parameter (URL-decoded), or null when absent. */
    private static String param(String query, String name) {
        if (query == null) {
            return null;
        }

        for (String pair : query.split("&")) {
            final int eq = pair.indexOf('=');

            if (eq <= 0) {
                continue;
            }

            if (name.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name());
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }

        return null;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);

        try (OutputStream outputStream = exchange.getResponseBody()) {
            outputStream.write(bytes);
        }
    }
}
