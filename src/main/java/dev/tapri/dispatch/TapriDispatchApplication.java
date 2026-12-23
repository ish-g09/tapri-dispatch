package dev.tapri.dispatch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

@SpringBootApplication
@EnableScheduling
public class TapriDispatchApplication {
    public static void main(String[] args) {
        normalizeDatabaseUrl();
        SpringApplication.run(TapriDispatchApplication.class, args);
    }

    /**
     * Render / Railway / Fly inject DATABASE_URL as postgres://user:pass@host:port/db.
     * Convert it to Spring's JDBC properties automatically when JDBC_DATABASE_URL isn't set.
     */
    static void normalizeDatabaseUrl() {
        String raw = System.getenv("DATABASE_URL");
        if (raw == null || raw.isBlank() || System.getenv("JDBC_DATABASE_URL") != null) return;
        if (!raw.startsWith("postgres://") && !raw.startsWith("postgresql://")) return;
        URI u = URI.create(raw);
        String jdbc = "jdbc:postgresql://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + u.getPath()
                + (u.getQuery() != null ? "?" + u.getQuery() : "");
        System.setProperty("spring.datasource.url", jdbc);
        if (u.getUserInfo() != null) {
            String[] parts = u.getUserInfo().split(":", 2);
            System.setProperty("spring.datasource.username", URLDecoder.decode(parts[0], StandardCharsets.UTF_8));
            if (parts.length == 2) {
                System.setProperty("spring.datasource.password", URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
            }
        }
    }
}
