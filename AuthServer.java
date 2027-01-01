import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** JDK 8 HTTP service for client login, roster and IRC. See README.md for the wire format. */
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

    interface Database {
        Connection open() throws SQLException;
    }

    private interface Endpoint {
        String handle(Map<String, String> query) throws SQLException;
    }

    private interface Transaction {
        String run(Connection connection) throws SQLException;
    }

    static final class RequestError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;

        RequestError(int status) {
            this.status = status;
        }
    }

    private static final String OK = "{\"ok\":true}";
    private static final String FAILED = "{\"ok\":false}";
    private static final Pattern USERNAME = Pattern.compile("[\\p{L}\\p{N}_.-]+");
    // A promotion to Admin suspends an existing mute for both sending and polling.
    private static final String MUTE_JOIN =
            " LEFT JOIN irc_mutes im ON im.user_id = u.id AND BINARY LOWER(TRIM(u.role)) <> 'admin' ";

    private final Database database;

    AuthServer(Database database) {
        this.database = database;
    }

    public static void main(String[] args) throws Exception {
        Class.forName("com.mysql.cj.jdbc.Driver");
        final HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        new AuthServer(() -> DriverManager.getConnection(JDBC_URL, DB_USER, DB_PASS)).registerRoutes(server);
        server.start();
        System.out.println("novoline auth server listening on :" + PORT);
    }

    void registerRoutes(HttpServer server) {
        route(server, "/auth/verify", this::verify);
        route(server, "/auth/roster", this::roster);
        route(server, "/irc/send", this::send);
        route(server, "/irc/poll", this::poll);
        route(server, "/irc/mute", this::mute);
    }

    private static void route(HttpServer server, String path, Endpoint endpoint) {
        server.createContext(path, exchange -> {
            try {
                // HttpServer contexts match prefixes. A suffix must never invoke a write.
                if (!path.equals(exchange.getRequestURI().getRawPath())) {
                    respond(exchange, 404, FAILED);
                } else if (!"GET".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Allow", "GET");
                    respond(exchange, 405, FAILED);
                } else {
                    final String result;
                    try {
                        result = endpoint.handle(parseQuery(exchange.getRequestURI().getRawQuery()));
                    } catch (RequestError e) {
                        respond(exchange, e.status, FAILED);
                        return;
                    } catch (SQLException | RuntimeException e) {
                        // JDBC messages can contain connection details. Never log the query either.
                        System.err.println(path + " failed (" + e.getClass().getSimpleName() + ")");
                        respond(exchange, 500, FAILED);
                        return;
                    }
                    respond(exchange, 200, result);
                }
            } finally {
                exchange.close();
            }
        });
    }

    private String inTransaction(Transaction action) throws SQLException {
        try (Connection connection = database.open()) {
            connection.setAutoCommit(false);
            try {
                final String result = action.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private String verify(Map<String, String> query) throws SQLException {
        final String username = username(query.get("username"));
        final String uid = required(query.get("uid"), 64, false);
        final String hwid = required(query.get("hwid"), 64, false);
        final String mc = optionalMc(query.get("mc"));

        return inTransaction(connection -> {
            final int id;
            final String storedHwid;
            final String role;
            // A concurrent login waits here and checks the value committed by the winner.
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, uid, hwid, role FROM users WHERE username = ? FOR UPDATE")) {
                select.setString(1, username);
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        return "{\"ok\":false,\"reason\":\"no_user\"}";
                    }
                    if (!uid.equals(rows.getString("uid"))) {
                        return "{\"ok\":false,\"reason\":\"bad_uid\"}";
                    }
                    id = rows.getInt("id");
                    storedHwid = rows.getString("hwid");
                    role = rows.getString("role");
                }
            }

            if (storedHwid == null || storedHwid.isEmpty()) {
                try (PreparedStatement bind = connection.prepareStatement(
                        "UPDATE users SET hwid = ? WHERE id = ? AND (hwid IS NULL OR hwid = '')")) {
                    bind.setString(1, hwid);
                    bind.setInt(2, id);
                    if (bind.executeUpdate() != 1) {
                        throw new SQLException("HWID binding failed");
                    }
                }
            } else if (!hwid.equals(storedHwid)) {
                return "{\"ok\":false,\"reason\":\"hwid_mismatch\"}";
            }
            if (mc != null) {
                storeMcName(connection, id, mc);
            }
            return "{\"ok\":true,\"role\":\"" + escapedRole(role) + "\"}";
        });
    }

    private static void storeMcName(Connection connection, int id, String mc) throws SQLException {
        // Transfer the Minecraft name to the latest successful login in the same transaction.
        try (PreparedStatement clear = connection.prepareStatement(
                "UPDATE users SET mc_name = NULL WHERE mc_name = ? AND id <> ?")) {
            clear.setString(1, mc);
            clear.setInt(2, id);
            clear.executeUpdate();
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE users SET mc_name = ? WHERE id = ?")) {
            update.setString(1, mc);
            update.setInt(2, id);
            update.executeUpdate();
        }
    }

    private String roster(Map<String, String> query) throws SQLException {
        final StringBuilder json = new StringBuilder("{\"users\":[");
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT mc_name, username, role FROM users WHERE mc_name IS NOT NULL AND mc_name <> ''");
             ResultSet rows = statement.executeQuery()) {
            boolean first = true;
            while (rows.next()) {
                if (!first) {
                    json.append(',');
                }
                first = false;
                json.append("{\"mc\":\"").append(escape(rows.getString("mc_name")))
                        .append("\",\"username\":\"").append(escape(rows.getString("username")))
                        .append("\",\"role\":\"").append(escapedRole(rows.getString("role"))).append("\"}");
            }
        }
        return json.append("]}").toString();
    }

    private String send(Map<String, String> query) throws SQLException {
        final String sender = username(query.get("username"));
        final String mc = optionalMc(query.get("mc"));
        final String text = required(query.get("text"), 512, true);

        // Store the account's canonical spelling. The client supplies no proof of identity.
        final String sql = "INSERT INTO irc_messages (username, mc_name, text, ts) "
                + "SELECT u.username, ?, ?, ? FROM users u" + MUTE_JOIN
                + "WHERE u.username = ? AND BINARY LOWER(u.username) = BINARY LOWER(?) AND im.user_id IS NULL";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, mc);
            statement.setString(2, text);
            statement.setLong(3, System.currentTimeMillis());
            statement.setString(4, sender);
            statement.setString(5, sender);
            if (statement.executeUpdate() != 1) {
                throw new RequestError(403);
            }
        }
        return OK;
    }

    private String poll(Map<String, String> query) throws SQLException {
        final int since = since(query.get("since"));
        final StringBuilder json = new StringBuilder("{\"messages\":[");
        final String sql = "SELECT m.id, m.username, m.text, u.role FROM irc_messages m "
                + "LEFT JOIN users u ON u.username = m.username" + MUTE_JOIN
                + "WHERE m.id > ? AND im.user_id IS NULL ORDER BY m.id LIMIT 50";
        try (Connection connection = database.open();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, since);
            try (ResultSet rows = statement.executeQuery()) {
                boolean first = true;
                while (rows.next()) {
                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    json.append("{\"id\":").append(rows.getInt("id"))
                            .append(",\"username\":\"").append(escape(rows.getString("username")))
                            .append("\",\"role\":\"").append(escapedRole(rows.getString("role")))
                            .append("\",\"text\":\"").append(escape(rows.getString("text"))).append("\"}");
                }
            }
        }
        return json.append("]}").toString();
    }

    static final class Account {
        final int id;
        final String role;

        Account(int id, String role) {
            this.id = id;
            this.role = role;
        }

        boolean isAdmin() {
            return role != null && "admin".equals(role.trim().toLowerCase(Locale.ROOT));
        }
    }

    static void authorizeMute(Account actor, Account target) {
        if (actor == null || !actor.isAdmin()) {
            throw new RequestError(403);
        }
        if (target == null) {
            throw new RequestError(404);
        }
        if (actor.id == target.id || target.isAdmin()) {
            throw new RequestError(403);
        }
    }

    private String mute(Map<String, String> query) throws SQLException {
        final String actorName = username(query.get("username"));
        final String targetName = username(query.get("target"));
        final boolean muted = parseMuted(query.get("muted"));

        return inTransaction(connection -> {
            Account actor = null;
            Account target = null;
            // Keep both roles stable until the state change commits, including on unmute.
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id, username, role FROM users WHERE username IN (?, ?) ORDER BY id FOR UPDATE")) {
                select.setString(1, actorName);
                select.setString(2, targetName);
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        final String name = rows.getString("username");
                        final Account account = new Account(rows.getInt("id"), rows.getString("role"));
                        if (actorName.equalsIgnoreCase(name)) {
                            actor = account;
                        }
                        if (targetName.equalsIgnoreCase(name)) {
                            target = account;
                        }
                    }
                }
            }
            authorizeMute(actor, target);
            final String sql = muted
                    ? "INSERT INTO irc_mutes (user_id) VALUES (?) ON DUPLICATE KEY UPDATE user_id = VALUES(user_id)"
                    : "DELETE FROM irc_mutes WHERE user_id = ?";
            try (PreparedStatement update = connection.prepareStatement(sql)) {
                update.setInt(1, target.id);
                update.executeUpdate();
            }
            return OK;
        });
    }

    static Map<String, String> parseQuery(String raw) {
        final Map<String, String> query = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return query;
        }
        for (String pair : raw.split("&", -1)) {
            final int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new RequestError(400);
            }
            final String name = decode(pair.substring(0, eq));
            final String value = decode(pair.substring(eq + 1));
            if (query.put(name, value) != null) {
                throw new RequestError(400);
            }
        }
        return query;
    }

    private static String decode(String raw) {
        try {
            final String decoded = URLDecoder.decode(raw, StandardCharsets.UTF_8.name());
            // URLDecoder replaces malformed byte sequences instead of reporting them.
            if (decoded.indexOf('\uFFFD') >= 0) {
                throw new RequestError(400);
            }
            return decoded;
        } catch (IllegalArgumentException | UnsupportedEncodingException e) {
            throw new RequestError(400);
        }
    }

    private static String required(String value, int limit, boolean allowSpaces) {
        if (value == null || value.codePointCount(0, value.length()) > limit) {
            throw new RequestError(400);
        }
        boolean blank = true;
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            final boolean space = Character.isWhitespace(c) || Character.isSpaceChar(c);
            if (Character.isISOControl(c) || (!allowSpaces && space)) {
                throw new RequestError(400);
            }
            if (!space) {
                blank = false;
            }
        }
        if (blank) {
            throw new RequestError(400);
        }
        return value;
    }

    private static String username(String value) {
        if (!USERNAME.matcher(required(value, 64, false)).matches()) {
            throw new RequestError(400);
        }
        return value;
    }

    private static String optionalMc(String value) {
        // UserAuth sends mc= when no Minecraft session name is available.
        return value == null || value.isEmpty() ? null : required(value, 32, false);
    }

    static boolean parseMuted(String value) {
        if ("true".equals(value)) {
            return true;
        }
        if ("false".equals(value)) {
            return false;
        }
        throw new RequestError(400);
    }

    static int since(String value) {
        if (value == null) {
            return 0;
        }
        if (!value.matches("[0-9]+")) {
            throw new RequestError(400);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new RequestError(400);
        }
    }

    private static String escapedRole(String role) {
        return role == null || role.isEmpty() ? "Default" : escape(role);
    }

    static String escape(String value) {
        final StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            switch (c) {
                case '"':  escaped.append("\\\""); break;
                case '\\': escaped.append("\\\\"); break;
                case '\b': escaped.append("\\b"); break;
                case '\f': escaped.append("\\f"); break;
                case '\n': escaped.append("\\n"); break;
                case '\r': escaped.append("\\r"); break;
                case '\t': escaped.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) c));
                    } else {
                        escaped.append(c);
                    }
            }
        }
        return escaped.toString();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
