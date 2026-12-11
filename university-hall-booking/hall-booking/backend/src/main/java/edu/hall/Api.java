package edu.hall;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import edu.hall.booking.Bookings;
import edu.hall.booking.Scheduling;
import edu.hall.catalog.Catalog;
import edu.hall.identity.Auth;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
public class Api {
    private final Auth auth;
    private final Bookings bookings;
    private final Catalog catalog;
    private final Scheduling scheduling;
    private final JdbcTemplate db;

    public Api(Auth auth, Bookings bookings, Catalog catalog, Scheduling scheduling, JdbcTemplate db) {
        this.auth = auth;
        this.bookings = bookings;
        this.catalog = catalog;
        this.scheduling = scheduling;
        this.db = db;
    }

    @PostMapping("/auth/login")
    Object login(@RequestBody Map<String, String> body) {
        return auth.login(body.get("email"), body.get("password"));
    }

    @GetMapping("/halls")
    Object halls(@RequestParam(defaultValue = "0") int capacity, @RequestParam(defaultValue = "") String building,
                 @RequestParam(defaultValue = "") String equipment) {
        return catalog.halls(capacity, building, equipment);
    }

    @GetMapping("/settings")
    Object settings() {
        return Map.of("campus_zone", scheduling.campusZone());
    }

    @GetMapping("/schedule")
    Object schedule() {
        return catalog.schedule();
    }

    @GetMapping("/calendar.ics")
    ResponseEntity<String> calendar() {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/calendar;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=campus-calendar.ics")
            .body(catalog.calendar());
    }

    @GetMapping("/bookings")
    Object list(@RequestHeader(value = "Authorization", required = false) String header) {
        return bookings.list(auth.user(header));
    }

    @GetMapping("/bookings/{id}")
    Object get(@RequestHeader(value = "Authorization", required = false) String header, @PathVariable long id) {
        return bookings.get(auth.user(header), id);
    }

    @GetMapping("/bookings/{id}/document")
    ResponseEntity<byte[]> document(@RequestHeader(value = "Authorization", required = false) String header,
                                    @PathVariable long id) {
        var document = bookings.document(auth.user(header), id);
        var disposition = ContentDisposition.attachment().filename(document.name(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .header("X-Content-Type-Options", "nosniff")
            .body(document.content());
    }

    @PostMapping(value = "/bookings", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Object create(@RequestHeader(value = "Authorization", required = false) String header,
                  @RequestBody Bookings.Request request) {
        return bookings.create(auth.user(header, "REQUESTER"), request, null);
    }

    @PostMapping(value = "/bookings", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    Object upload(@RequestHeader(value = "Authorization", required = false) String header,
                  @RequestPart("booking") Bookings.Request request,
                  @RequestPart(value = "document", required = false) MultipartFile file) throws IOException {
        var user = auth.user(header, "REQUESTER");
        if (file == null || file.isEmpty()) {
            return bookings.create(user, request, null);
        }
        String name = file.getOriginalFilename();
        name = name == null ? "" : name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "").strip();
        if (name.length() > 180) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Attachment filename is too long.");
        }
        return bookings.create(user, request, new Bookings.Document(name.isEmpty() ? "document" : name, file.getBytes()));
    }

    @PostMapping("/bookings/{id}/{action}")
    Object transition(@RequestHeader(value = "Authorization", required = false) String header,
                      @PathVariable long id, @PathVariable String action,
                      @RequestBody(required = false) Map<String, String> body) {
        return bookings.transition(auth.user(header), id, action, body == null ? "" : body.getOrDefault("reason", ""));
    }

    @GetMapping("/admin/categories")
    Object categories(@RequestHeader(value = "Authorization", required = false) String header) {
        auth.user(header, "ADMIN");
        return catalog.categories();
    }

    @PostMapping("/admin/categories")
    @ResponseStatus(HttpStatus.CREATED)
    Object category(@RequestHeader(value = "Authorization", required = false) String header,
                    @RequestBody Catalog.Category category) {
        auth.user(header, "ADMIN");
        return catalog.addCategory(category);
    }

    @PostMapping("/admin/halls")
    Object hall(@RequestHeader(value = "Authorization", required = false) String header,
                @RequestBody Catalog.Hall hall) {
        auth.user(header, "ADMIN");
        return catalog.save(hall);
    }

    @DeleteMapping("/admin/halls/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeHall(@RequestHeader(value = "Authorization", required = false) String header, @PathVariable long id) {
        auth.user(header, "ADMIN");
        catalog.remove(id);
    }

    @GetMapping("/admin/users")
    Object users(@RequestHeader(value = "Authorization", required = false) String header) {
        auth.user(header, "ADMIN");
        return db.queryForList("select id, name, email, role from users order by id");
    }

    @PutMapping("/admin/users/{id}/role")
    Object role(@RequestHeader(value = "Authorization", required = false) String header, @PathVariable long id,
                @RequestBody Map<String, String> body) {
        auth.user(header, "ADMIN");
        db.update("update users set role = ? where id = ?", body.get("role"), id);
        return Map.of("ok", true);
    }

    @GetMapping("/admin/audit")
    Object audit(@RequestHeader(value = "Authorization", required = false) String header) {
        auth.user(header, "ADMIN");
        return db.queryForList("select * from audit order by id desc limit 200");
    }

    @GetMapping("/admin/analytics")
    Object analytics(@RequestHeader(value = "Authorization", required = false) String header) {
        auth.user(header, "ADMIN");
        return catalog.analytics();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> expectedError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(error.getBody());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<?> integrityError(DataIntegrityViolationException error) {
        // PostgreSQL exclusion violation. Other integrity errors receive a generic response.
        boolean overlap = error.getMostSpecificCause() instanceof java.sql.SQLException sql
            && "23P01".equals(sql.getSQLState());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("title",
            overlap ? "This hall is already reserved for that time." : "The change conflicts with existing data."));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
    ResponseEntity<?> invalidInput() {
        return ResponseEntity.badRequest().body(Map.of("title", "Invalid input. Check the dates and required fields."));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> oversized() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
            .body(Map.of("title", "The attachment must be 5 MB or smaller."));
    }
}
