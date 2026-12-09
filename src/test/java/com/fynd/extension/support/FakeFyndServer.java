package com.fynd.extension.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A small local stand-in for the Fynd platform: it answers the extension details call and the OAuth token
 * endpoints the way Fynd does, and records every request it receives. No network, no credentials.
 */
public class FakeFyndServer implements AutoCloseable {

    public static final String ONLINE_ACCESS = "ONLINE-ACCESS-TOKEN-1";
    public static final String OFFLINE_ACCESS = "OFFLINE-ACCESS-TOKEN-1";
    public static final String OFFLINE_REFRESH = "OFFLINE-REFRESH-TOKEN-1";
    public static final String RENEWED_ACCESS = "RENEWED-ACCESS-TOKEN-1";

    public static class Recorded {
        public final String method;
        public final String path;
        public final String query;
        public final String authorization;
        public final String body;

        Recorded(String method, String path, String query, String authorization, String body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.authorization = authorization;
            this.body = body;
        }
    }

    private final HttpServer server;
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final String baseUrl;

    public FakeFyndServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            requests.add(new Recorded(exchange.getRequestMethod(), path, exchange.getRequestURI().getRawQuery(),
                                      exchange.getRequestHeaders().getFirst("Authorization"), body));
            int status = 200;
            String response;
            if (path.matches("/service/panel/partners/v1.0/extensions/details/.+")) {
                response = "{\"name\":\"Test extension\",\"extension_type\":\"public\","
                        + "\"base_url\":\"http://ext.test\",\"scope\":[\"company/products\"]}";
            } else if (path.endsWith("/oauth/token")) {
                if (body.contains("grant_type=refresh_token")) {
                    // like Fynd: a new access token, and the SAME refresh token comes back
                    response = tokenJson(RENEWED_ACCESS, formValue(body, "refresh_token"), 3599, false);
                } else {
                    response = tokenJson(ONLINE_ACCESS, null, 21599, true);
                }
            } else if (path.endsWith("/oauth/offline-token")) {
                response = tokenJson(OFFLINE_ACCESS, OFFLINE_REFRESH, 3599, false);
            } else {
                status = 404;
                response = "{}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static String tokenJson(String access, String refresh, int expiresIn, boolean withUser) {
        StringBuilder sb = new StringBuilder("{\"access_token\":\"").append(access).append("\",");
        if (refresh != null) {
            sb.append("\"refresh_token\":\"").append(refresh).append("\",");
        }
        sb.append("\"token_type\":\"Bearer\",\"expires_in\":").append(expiresIn)
          .append(",\"scope\":[\"company/products\"]");
        if (withUser) {
            sb.append(",\"current_user\":{\"id\":\"user-1\"}");
        }
        return sb.append("}").toString();
    }

    private static String formValue(String form, String name) {
        Matcher m = Pattern.compile("(?:^|&)" + Pattern.quote(name) + "=([^&]*)").matcher(form);
        return m.find() ? URLDecoder.decode(m.group(1), StandardCharsets.UTF_8) : null;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public List<Recorded> requests() {
        return requests;
    }

    public List<Recorded> requestsEndingWith(String suffix) {
        return requests.stream().filter(r -> r.path.endsWith(suffix)).collect(Collectors.toList());
    }

    public void clear() {
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
