import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Offline tests. Only a loopback socket is used, and no JDBC driver is needed. */
public final class AuthServerTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        queryAndJson();
        mutePolicy();
        http();
        System.out.println("PASS " + checks + " checks (offline, no database)");
    }

    private static void check(boolean passed, String description) {
        if (!passed) {
            throw new AssertionError(description);
        }
        checks++;
    }

    private static void reject(int status, Runnable action) {
        try {
            action.run();
            throw new AssertionError("expected rejection " + status);
        } catch (AuthServer.RequestError e) {
            check(e.status == status, "wrong rejection status");
        }
    }

    private static void queryAndJson() {
        Map<String, String> parsed = AuthServer.parseQuery("text=%E4%BD%A0+%26%2B%3D!&%6Dc=&id=a=b");
        check("你 &+=!".equals(parsed.get("text")), "UTF-8, spaces and escaped delimiters");
        check("".equals(parsed.get("mc")), "empty optional mc");
        check("a=b".equals(parsed.get("id")), "split only at first equals sign");
        check(AuthServer.parseQuery(null).isEmpty(), "no query");
        for (String bad : new String[]{"a=%", "a=%zz", "a=%C3%28", "a=1&%61=2", "=1", "a", "a=1&"}) {
            reject(400, () -> AuthServer.parseQuery(bad));
        }
        check(AuthServer.since(null) == 0, "default cursor");
        check(AuthServer.since("2147483647") == Integer.MAX_VALUE, "maximum cursor");
        for (String bad : new String[]{"", "-1", "+1", "1.0", "2147483648"}) {
            reject(400, () -> AuthServer.since(bad));
        }

        check("\\\"\\\\\\b\\f\\n\\r\\t你😀".equals(AuthServer.escape("\"\\\b\f\n\r\t你😀")),
                "quotes, backslash, short escapes and Unicode");
        for (int i = 0; i < 32; i++) {
            String escaped = AuthServer.escape(String.valueOf((char) i));
            check(escaped.equals(String.format("\\u%04x", i))
                    || (i == 8 && escaped.equals("\\b")) || (i == 9 && escaped.equals("\\t"))
                    || (i == 10 && escaped.equals("\\n")) || (i == 12 && escaped.equals("\\f"))
                    || (i == 13 && escaped.equals("\\r")), "JSON control " + i);
        }
    }

    private static void mutePolicy() {
        check(AuthServer.parseMuted("true"), "mute");
        check(!AuthServer.parseMuted("false"), "unmute");
        for (String bad : new String[]{null, "", "TRUE", "1", "yes", " false"}) {
            reject(400, () -> AuthServer.parseMuted(bad));
        }
        AuthServer.Account admin = new AuthServer.Account(1, "Admin");
        AuthServer.Account user = new AuthServer.Account(2, "Default");
        AuthServer.authorizeMute(admin, user);
        AuthServer.authorizeMute(admin, new AuthServer.Account(3, "Beta"));
        reject(403, () -> AuthServer.authorizeMute(null, user));
        reject(403, () -> AuthServer.authorizeMute(user, admin));
        reject(403, () -> AuthServer.authorizeMute(new AuthServer.Account(3, "Beta"), user));
        reject(403, () -> AuthServer.authorizeMute(new AuthServer.Account(3, null), user));
        reject(403, () -> AuthServer.authorizeMute(new AuthServer.Account(3, "Adm\u0131n"), user));
        reject(404, () -> AuthServer.authorizeMute(admin, null));
        reject(403, () -> AuthServer.authorizeMute(admin, admin));
        reject(403, () -> AuthServer.authorizeMute(admin, new AuthServer.Account(1, "Default")));
        reject(403, () -> AuthServer.authorizeMute(admin, new AuthServer.Account(4, " admin ")));
    }

    private static String repeat(String value, int count) {
        return String.join("", Collections.nCopies(count, value));
    }

    private static void http() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger opens = new AtomicInteger();
        new AuthServer(() -> {
            opens.incrementAndGet();
            throw new SQLException("offline test exception must stay private");
        }).registerRoutes(server);
        server.start();
        try {
            final String base = "http://127.0.0.1:" + server.getAddress().getPort();
            final String verify = "/auth/verify?username=actor&uid=one&hwid=device";
            final String send = "/irc/send?username=sender&text=";
            final String mute = "/irc/mute?username=actor&target=player&muted=";
            for (String path : new String[]{verify, "/auth/roster", send + "chat", "/irc/poll", mute + "true"}) {
                for (String method : new String[]{"POST", "PUT", "DELETE", "HEAD"}) {
                    response(base, method, path, 405);
                }
            }
            response(base, "GET", "/irc/send/extra?username=sender&text=chat", 404);
            String tooLong = repeat("a", 65);
            String emoji = "%F0%9F%98%80";
            for (String path : new String[]{
                    "/auth/verify?username=actor&uid=one", verify + "&mc=" + repeat("a", 33),
                    "/auth/verify?username=actor&uid=&hwid=device", "/auth/verify?username=actor&uid=one&hwid=",
                    "/auth/verify?username=actor&uid=" + tooLong + "&hwid=device",
                    "/auth/verify?username=actor&uid=one&hwid=" + tooLong,
                    "/irc/send?text=chat", "/irc/send?username=&text=chat",
                    "/irc/send?username=bad+name&text=chat", "/irc/send?username=bad%00name&text=chat",
                    "/irc/send?username=%C2%A7cName&text=chat", "/irc/send?username=" + tooLong + "&text=chat",
                    send, send + "%E3%80%80+", send + "line%0Abreak", send + repeat("a", 513),
                    send + repeat(emoji, 513), send + "chat&mc=" + repeat("b", 33),
                    "/irc/poll?since=-1", "/irc/poll?since=bad", "/irc/poll?since=1&since=2",
                    "/irc/mute?username=actor&target=player", "/irc/mute?username=actor&muted=true",
                    "/irc/mute?target=player&muted=false", mute + "invalid", mute + "true&muted=false",
                    "/irc/mute?username=actor&target=" + tooLong + "&muted=true"}) {
                response(base, "GET", path, 400);
            }
            check(opens.get() == 0, "invalid requests must not access the database");

            // Valid requests reach the deliberately unavailable connection factory.
            String max = repeat("a", 64);
            String[] valid = {verify + "&mc=", "/auth/roster", send + repeat(emoji, 512),
                    "/irc/poll?since=0", mute + "true", mute + "false",
                    "/auth/verify?username=" + max + "&uid=" + max + "&hwid=" + max + "&mc=" + repeat("b", 32)};
            for (String path : valid) {
                response(base, "GET", path, 500);
            }
            check(opens.get() == valid.length, "valid requests must reach the database boundary");
        } finally {
            server.stop(0);
        }
    }

    private static void response(String base, String method, String path, int status) throws Exception {
        HttpURLConnection http = (HttpURLConnection) new URL(base + path).openConnection(Proxy.NO_PROXY);
        http.setConnectTimeout(3000);
        http.setReadTimeout(3000);
        http.setRequestMethod(method);
        try {
            String label = method + " " + path.split("\\?", 2)[0];
            int actual = http.getResponseCode();
            check(actual == status, label + " expected " + status + ", got " + actual);
            if (status == 405) {
                check("GET".equals(http.getHeaderField("Allow")), label + " Allow header");
            }
            check("application/json; charset=utf-8".equals(http.getContentType()), label + " content type");
            check("no-store".equals(http.getHeaderField("Cache-Control")), label + " cache control");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try (InputStream input = http.getErrorStream()) {
                if (input != null) {
                    int b;
                    while ((b = input.read()) != -1) {
                        body.write(b);
                    }
                }
            }
            String expected = "HEAD".equals(method) ? "" : "{\"ok\":false}";
            check(expected.equals(body.toString("UTF-8")), label + " unexpected error body");
        } finally {
            http.disconnect();
        }
    }
}
