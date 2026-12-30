package de.speaker;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Spotify Web API mit PKCE-Login (ohne Client Secret). Alles laeuft in einem eigenen Thread. */
public class Spotify {
    private static final String REDIRECT = "http://127.0.0.1:8888/callback";
    private final HttpClient http = HttpClient.newHttpClient();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "spotify-speaker");
        t.setDaemon(true);
        return t;
    });
    private final Path file;
    private final Consumer<String> say;
    private String clientId, refreshToken, accessToken;
    private long expires;
    private HttpServer server;

    private interface Task { void run() throws Exception; }

    public Spotify(Path file, Consumer<String> say) {
        this.file = file;
        this.say = say;
        try {
            if (Files.exists(file)) {
                JsonObject o = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                clientId = o.get("clientId").getAsString();
                refreshToken = o.get("refreshToken").getAsString();
            }
        } catch (Exception e) {
            say.accept("Konfiguration unlesbar, bitte neu einloggen.");
        }
    }

    private void async(Task task) {
        worker.execute(() -> {
            try { task.run(); }
            catch (Exception e) { say.accept(e.getMessage()); }
        });
    }

    public void login(String id) {
        async(() -> {
            byte[] random = new byte[48];
            new SecureRandom().nextBytes(random);
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            String verifier = b64.encodeToString(random);
            String challenge = b64.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            String state = verifier.substring(0, 16);

            if (server != null) server.stop(0);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8888), 0);
            server.createContext("/callback", ex -> {
                String q = String.valueOf(ex.getRequestURI().getQuery());
                Matcher code = Pattern.compile("(?:^|&)code=([^&]+)").matcher(q);
                boolean ok = q.contains("state=" + state) && code.find();
                byte[] page = (ok ? "Fertig! Zurueck zu Minecraft." : "Login fehlgeschlagen.").getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, page.length);
                ex.getResponseBody().write(page);
                ex.close();
                if (!ok) return;
                String value = code.group(1);
                async(() -> {
                    clientId = id;
                    token(Map.of("grant_type", "authorization_code", "code", value,
                            "redirect_uri", REDIRECT, "client_id", id, "code_verifier", verifier));
                    server.stop(0);
                    say.accept("Mit Spotify verbunden.");
                });
            });
            server.start();

            String url = "https://accounts.spotify.com/authorize?" + form(Map.of(
                    "client_id", id, "response_type", "code", "redirect_uri", REDIRECT,
                    "code_challenge_method", "S256", "code_challenge", challenge, "state", state,
                    "scope", "user-modify-playback-state user-read-playback-state"));
            openBrowser(url);
            say.accept("Bitte im Browser bei Spotify zustimmen.");
        });
    }

    private void openBrowser(String url) throws IOException {
        String os = System.getProperty("os.name").toLowerCase();
        List<String> cmd = os.contains("win") ? List.of("rundll32", "url.dll,FileProtocolHandler", url)
                : os.contains("mac") ? List.of("open", url) : List.of("xdg-open", url);
        new ProcessBuilder(cmd).start();
    }

    private static String form(Map<String, String> values) {
        StringBuilder b = new StringBuilder();
        values.forEach((k, v) -> b.append(b.isEmpty() ? "" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        return b.toString();
    }

    private void token(Map<String, String> values) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://accounts.spotify.com/api/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form(values))).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("Login-Fehler " + r.statusCode() + ", bitte neu einloggen.");
        JsonObject o = JsonParser.parseString(r.body()).getAsJsonObject();
        accessToken = o.get("access_token").getAsString();
        expires = System.currentTimeMillis() + (o.get("expires_in").getAsLong() - 60) * 1000;
        if (o.has("refresh_token")) refreshToken = o.get("refresh_token").getAsString();
        Files.writeString(file, new Gson().toJson(Map.of("clientId", clientId, "refreshToken", refreshToken)));
    }

    private String call(String method, String path, String body) throws Exception {
        if (refreshToken == null) throw new IOException("Erst einloggen: /speaker login <ClientID>");
        if (accessToken == null || System.currentTimeMillis() > expires) {
            token(Map.of("grant_type", "refresh_token", "refresh_token", refreshToken, "client_id", clientId));
        }
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.spotify.com/v1/me/player" + path))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 404) throw new IOException("Kein aktives Geraet. Starte in der Spotify-App kurz ein Lied.");
        if (r.statusCode() >= 300) throw new IOException("Spotify-Fehler " + r.statusCode() + ": " + r.body());
        return r.body();
    }

    public void play(String link) {
        async(() -> {
            Matcher m = Pattern.compile("(track|album|playlist|artist)[/:]([A-Za-z0-9]{22})").matcher(link);
            if (!m.find()) throw new IOException("Das ist kein Spotify-Link.");
            String uri = "spotify:" + m.group(1) + ":" + m.group(2);
            call("PUT", "/play", m.group(1).equals("track")
                    ? "{\"uris\":[\"" + uri + "\"]}" : "{\"context_uri\":\"" + uri + "\"}");
        });
    }

    public void toggle() {
        async(() -> {
            String state = call("GET", "", "");
            boolean playing = !state.isBlank()
                    && JsonParser.parseString(state).getAsJsonObject().get("is_playing").getAsBoolean();
            call("PUT", playing ? "/pause" : "/play", "");
        });
    }

    public void pause() {
        async(() -> {
            String state = call("GET", "", "");
            if (!state.isBlank() && JsonParser.parseString(state).getAsJsonObject().get("is_playing").getAsBoolean()) {
                call("PUT", "/pause", "");
            }
        });
    }

    public void next() { async(() -> call("POST", "/next", "")); }

    public void volume(int percent) { async(() -> call("PUT", "/volume?volume_percent=" + percent, "")); }
}
