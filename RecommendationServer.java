package animeverse;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class RecommendationServer {
    private static final int MAX_REQUEST_BYTES = 16 * 1024;
    private static final String PLACEHOLDER = "<!-- SAVED_RECOMMENDATIONS -->";

    private RecommendationServer() {
    }

    public static void main(String[] args) throws IOException, SQLException {
        Path webRoot = Path.of(System.getProperty("animeverse.webRoot", "."))
                .toAbsolutePath()
                .normalize();
        Path databasePath = webRoot.resolve("data").resolve("recommendations.db");
        Files.createDirectories(databasePath.getParent());
        initializeDatabase(databasePath);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
        server.createContext("/recommend", exchange -> handleSubmission(exchange, databasePath));
        server.createContext("/recommend/delete",
                exchange -> handleDeleteRecommendation(exchange, databasePath));
        server.createContext("/pages/recommend.html",
                exchange -> serveRecommendationPage(exchange, webRoot, databasePath));
        server.createContext("/", exchange -> serveStaticFile(exchange, webRoot, databasePath));
        server.start();
        System.out.println("Anime Verse is running at http://127.0.0.1:8080/");
        System.out.println("SQLite database: " + databasePath);
    }

    private static void initializeDatabase(Path databasePath) throws SQLException {
        String databaseUrl = "jdbc:sqlite:" + databasePath;
        try (Connection connection = DriverManager.getConnection(databaseUrl);
             Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS recommendations (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        name TEXT NOT NULL,
                        anime TEXT NOT NULL,
                        rating TEXT NOT NULL,
                        why TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """);
        }
    }

    private static void handleSubmission(HttpExchange exchange, Path databasePath) throws IOException {
        if (!"/recommend".equals(exchange.getRequestURI().getPath())) {
            sendHtml(exchange, 404, errorPage("Page not found."));
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendHtml(exchange, 405, errorPage("Submit the recommendation form to save a recommendation."));
            return;
        }

        try {
            Map<String, String> values = parseForm(exchange);
            saveRecommendation(databasePath, values);
            exchange.getResponseHeaders().set("Location", "/pages/thanks.html");
            exchange.sendResponseHeaders(303, -1);
            exchange.close();
        } catch (IllegalArgumentException exception) {
            sendHtml(exchange, 400, errorPage(exception.getMessage()));
        } catch (SQLException exception) {
            System.err.println("Could not save recommendation: " + exception.getMessage());
            sendHtml(exchange, 500, errorPage("The recommendation could not be saved. Please try again."));
        }
    }

    private static void handleDeleteRecommendation(HttpExchange exchange, Path databasePath) throws IOException {
        if (!"/recommend/delete".equals(exchange.getRequestURI().getPath())) {
            sendHtml(exchange, 404, errorPage("Page not found."));
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendHtml(exchange, 405, errorPage("Use a recommendation's delete button to remove it."));
            return;
        }

        try {
            long id = parseRecommendationId(exchange);
            deleteRecommendation(databasePath, id);
            exchange.getResponseHeaders().set("Location", "/pages/recommend.html");
            exchange.sendResponseHeaders(303, -1);
            exchange.close();
        } catch (IllegalArgumentException exception) {
            sendHtml(exchange, 400, errorPage(exception.getMessage()));
        } catch (SQLException exception) {
            System.err.println("Could not delete recommendation: " + exception.getMessage());
            sendHtml(exchange, 500, errorPage("The recommendation could not be deleted. Please try again."));
        }
    }

    private static Map<String, String> parseForm(HttpExchange exchange) throws IOException {
        Map<String, String> values = parseFormFields(exchange);
        String name = values.getOrDefault("name", "").strip();
        String anime = values.getOrDefault("anime", "").strip();
        String rating = values.getOrDefault("rating", "").strip();
        String why = values.getOrDefault("why", "").strip();
        if (name.isEmpty() || anime.isEmpty() || rating.isEmpty()) {
            throw new IllegalArgumentException("Name, anime, and rating are required.");
        }
        if (name.length() > 100 || anime.length() > 150 || rating.length() > 20 || why.length() > 2000) {
            throw new IllegalArgumentException("One or more fields exceed the allowed length.");
        }

        values.clear();
        values.put("name", name);
        values.put("anime", anime);
        values.put("rating", rating);
        values.put("why", why);
        return values;
    }

    private static long parseRecommendationId(HttpExchange exchange) throws IOException {
        String idValue = parseFormFields(exchange).getOrDefault("id", "");
        try {
            long id = Long.parseLong(idValue);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // Report malformed or non-positive IDs as invalid form input below.
        }
        throw new IllegalArgumentException("The selected recommendation ID is invalid.");
    }

    private static Map<String, String> parseFormFields(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.startsWith("application/x-www-form-urlencoded")) {
            throw new IllegalArgumentException("The submitted form has an unsupported format.");
        }

        byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("The submitted recommendation is too large.");
        }

        Map<String, String> values = new HashMap<>();
        String encodedForm = new String(body, StandardCharsets.UTF_8);
        for (String pair : encodedForm.split("&")) {
            int separator = pair.indexOf('=');
            String encodedKey = separator < 0 ? pair : pair.substring(0, separator);
            String encodedValue = separator < 0 ? "" : pair.substring(separator + 1);
            String key = URLDecoder.decode(encodedKey, StandardCharsets.UTF_8);
            String value = URLDecoder.decode(encodedValue, StandardCharsets.UTF_8);
            values.put(key, value);
        }
        return values;
    }

    private static void saveRecommendation(Path databasePath, Map<String, String> values) throws SQLException {
        String sql = """
                INSERT INTO recommendations (name, anime, rating, why, created_at)
                VALUES (?, ?, ?, ?, ?)
                """;
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, values.get("name"));
            statement.setString(2, values.get("anime"));
            statement.setString(3, values.get("rating"));
            statement.setString(4, values.get("why"));
            statement.setString(5, Instant.now().toString());
            statement.executeUpdate();
        }
    }

    private static void deleteRecommendation(Path databasePath, long id) throws SQLException {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM recommendations WHERE id = ?")) {
            statement.setLong(1, id);
            statement.executeUpdate();
        }
    }

    private static void serveRecommendationPage(
            HttpExchange exchange,
            Path webRoot,
            Path databasePath
    ) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()) && !"HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            sendHtml(exchange, 405, errorPage("This page only supports GET requests."));
            return;
        }

        try {
            Path pagePath = webRoot.resolve("pages").resolve("recommend.html");
            String page = Files.readString(pagePath, StandardCharsets.UTF_8);
            if (!page.contains(PLACEHOLDER)) {
                sendHtml(exchange, 500, errorPage("The recommendations page is missing its database list placeholder."));
                return;
            }
            String renderedList = renderRecommendations(readRecommendations(databasePath));
            String renderedPage = page.replace(PLACEHOLDER, renderedList);
            sendHtml(exchange, 200, renderedPage);
        } catch (SQLException exception) {
            System.err.println("Could not read recommendations: " + exception.getMessage());
            sendHtml(exchange, 500, errorPage("Saved recommendations could not be loaded."));
        }
    }

    private static List<Recommendation> readRecommendations(Path databasePath) throws SQLException {
        List<Recommendation> recommendations = new ArrayList<>();
        String sql = """
                SELECT id, name, anime, rating, why, created_at
                FROM recommendations
                ORDER BY id DESC
                """;
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath);
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet results = statement.executeQuery()) {
            while (results.next()) {
                recommendations.add(new Recommendation(
                        results.getLong("id"),
                        results.getString("name"),
                        results.getString("anime"),
                        results.getString("rating"),
                        results.getString("why"),
                        results.getString("created_at")
                ));
            }
        }
        return recommendations;
    }

    private static String renderRecommendations(List<Recommendation> recommendations) {
        if (recommendations.isEmpty()) {
            return "<p>No recommendations saved yet.</p>";
        }

        StringBuilder html = new StringBuilder("<ul>");
        for (Recommendation recommendation : recommendations) {
            html.append("<li><strong>")
                    .append(escapeHtml(recommendation.anime()))
                    .append("</strong> (")
                    .append(escapeHtml(recommendation.rating()))
                    .append(") - recommended by ")
                    .append(escapeHtml(recommendation.name()));
            if (!recommendation.why().isBlank()) {
                html.append("<p>").append(escapeHtml(recommendation.why())).append("</p>");
            }
            html.append("<form class=\"delete-recommendation-form\" action=\"/recommend/delete\" method=\"post\">")
                    .append("<input type=\"hidden\" name=\"id\" value=\"")
                    .append(recommendation.id())
                    .append("\"><button class=\"delete-recommendation\" type=\"submit\">Delete</button></form></li>");
        }
        return html.append("</ul>").toString();
    }

    private static void serveStaticFile(HttpExchange exchange, Path webRoot, Path databasePath) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod()) && !"HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET, HEAD");
            sendHtml(exchange, 405, errorPage("This resource only supports GET requests."));
            return;
        }

        String requestPath = exchange.getRequestURI().getPath();
        if ("/".equals(requestPath)) {
            requestPath = "/wen.html";
        }
        Path filePath = webRoot.resolve(requestPath.substring(1)).normalize();
        if (!filePath.startsWith(webRoot)
                || filePath.startsWith(databasePath.getParent())
                || !Files.isRegularFile(filePath)) {
            sendHtml(exchange, 404, errorPage("File not found."));
            return;
        }

        byte[] content = Files.readAllBytes(filePath);
        String contentType = Files.probeContentType(filePath);
        exchange.getResponseHeaders().set(
                "Content-Type",
                contentType == null ? "application/octet-stream" : contentType
        );
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, content.length);
        try (var responseBody = exchange.getResponseBody()) {
            responseBody.write(content);
        }
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String errorPage(String message) {
        return """
                <!DOCTYPE html>
                <html lang="en">
                <head><meta charset="UTF-8"><title>Recommendation Error | Anime Verse</title></head>
                <body>
                  <main>
                    <h1>Recommendation could not be processed</h1>
                    <p>%s</p>
                    <a href="/pages/recommend.html">Return to the recommendation form</a>
                  </main>
                </body>
                </html>
                """.formatted(escapeHtml(message));
    }

    private static void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(status, body.length);
        try (var responseBody = exchange.getResponseBody()) {
            responseBody.write(body);
        }
    }

    private record Recommendation(long id, String name, String anime, String rating, String why, String createdAt) {
    }
}
