package edu.hall.notification;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
public class CalendarDelivery {
    public record Event(long id, String hall, OffsetDateTime start, OffsetDateTime end) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final String base;
    private final String token;

    public CalendarDelivery(ObjectMapper json, @Value("${booking.calendar-url}") String base,
                            @Value("${booking.calendar-token}") String token) {
        this.json = json;
        this.base = base.strip().replaceAll("/+$", "");
        this.token = token;
    }

    public void publish(Event event, boolean remove) throws IOException, InterruptedException {
        if (base.isEmpty()) {
            return;
        }
        var request = HttpRequest.newBuilder(URI.create(base + "/events/" + event.id()))
            .timeout(Duration.ofSeconds(3));
        if (!token.isBlank()) {
            request.header("Authorization", "Bearer " + token);
        }
        if (remove) {
            request.DELETE();
        } else {
            request.header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(event)));
        }
        int status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        if ((status < 200 || status >= 300) && !(remove && status == 404)) {
            throw new IOException("Calendar service returned HTTP " + status);
        }
    }
}
