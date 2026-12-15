package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

@Component
class JsonHttp {
    private final HttpClient client;
    private final ObjectMapper json;

    JsonHttp(HttpClient client, ObjectMapper json) {
        this.client = client;
        this.json = json;
    }

    HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).header("Accept", "application/json");
    }

    Reply send(HttpRequest request) {
        return send(client, request);
    }

    Reply send(HttpClient transport, HttpRequest request) {
        try {
            var result = transport.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode data = result.statusCode() >= 200 && result.statusCode() < 300
                    ? json.readTree(result.body()) : null;
            return new Reply(result.statusCode(), data);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Reply(0, null);
        } catch (IOException | IllegalArgumentException ex) {
            return new Reply(0, null);
        }
    }

    static String encode(String input) {
        return URLEncoder.encode(input, StandardCharsets.UTF_8);
    }

    record Reply(int status, JsonNode body) {
        Optional<JsonNode> success() {
            return status >= 200 && status < 300 ? Optional.ofNullable(body) : Optional.empty();
        }
    }
}
