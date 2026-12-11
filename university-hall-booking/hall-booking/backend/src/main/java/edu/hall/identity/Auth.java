package edu.hall.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Auth implements CommandLineRunner {
    public record User(long id, String role) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Environment environment;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private volatile byte[] signingKey;

    public Auth(JdbcTemplate db, ObjectMapper json, Environment environment) {
        this.db = db;
        this.json = json;
        this.environment = environment;
    }

    @Override
    public void run(String... args) {
        if (environment.acceptsProfiles(Profiles.of("worker"))) {
            return;
        }
        if (environment.getProperty("DEMO_ACCOUNTS", Boolean.class, true)) {
            for (String role : List.of("REQUESTER", "STAFF", "ADMIN")) {
                addDemoUser(role.toLowerCase(java.util.Locale.ROOT) + "@campus.test", role, role);
            }
            addDemoUser("student2@campus.test", "Student 2", "REQUESTER");
        }
    }

    private void addDemoUser(String email, String name, String role) {
        db.update("insert into users(email, name, password, role) values (?, ?, ?, ?) on conflict do nothing",
            email, name, bcrypt.encode("Demo123!"), role);
    }

    private synchronized byte[] loadSigningKey() {
        if (signingKey == null) {
            String configured = environment.getProperty("JWT_SECRET", "");
            if (!configured.isBlank()) {
                signingKey = configured.getBytes(StandardCharsets.UTF_8);
            } else {
                byte[] bytes = new byte[32];
                new SecureRandom().nextBytes(bytes);
                db.update("insert into app_secrets(name, value) values ('jwt', ?) on conflict do nothing", encode(bytes));
                signingKey = Base64.getUrlDecoder().decode(db.queryForObject(
                    "select value from app_secrets where name = 'jwt'", String.class));
            }
        }
        return signingKey;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private byte[] sign(String data) throws java.security.GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(loadSigningKey(), "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    public Map<String, Object> login(String email, String password) {
        try {
            var user = db.queryForMap("select id, name, password, role from users where email = ?", email);
            if (password == null || !bcrypt.matches(password, (String) user.get("password"))) {
                throw unauthorized();
            }
            String data = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encode(json.writeValueAsBytes(Map.of("sub", user.get("id"),
                    "exp", Instant.now().getEpochSecond() + 3600)));
            return Map.of("token", data + "." + encode(sign(data)), "role", user.get("role"), "name", user.get("name"));
        } catch (Exception failure) {
            throw unauthorized();
        }
    }

    public User user(String header, String... roles) {
        if (header == null || !header.startsWith("Bearer ")) {
            throw unauthorized();
        }
        try {
            String[] parts = header.substring(7).split("\\.", -1);
            if (parts.length != 3 || !MessageDigest.isEqual(sign(parts[0] + "." + parts[1]),
                Base64.getUrlDecoder().decode(parts[2]))) {
                throw unauthorized();
            }
            var payload = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
            if (payload.path("exp").asLong() <= Instant.now().getEpochSecond()) {
                throw unauthorized();
            }
            long id = payload.path("sub").asLong();
            String role = db.queryForObject("select role from users where id = ?", String.class, id);
            if (roles.length > 0 && !Arrays.asList(roles).contains(role)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This action requires a different role.");
            }
            return new User(id, role);
        } catch (ResponseStatusException expected) {
            throw expected;
        } catch (Exception failure) {
            throw unauthorized();
        }
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in with valid credentials.");
    }
}
