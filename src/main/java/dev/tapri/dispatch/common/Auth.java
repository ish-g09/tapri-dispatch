package dev.tapri.dispatch.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class Auth {
    private Auth() {}

    public record User(UUID id, String role) {}

    /** Put on a controller method: any logged-in user, or only the listed roles. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface Required {
        String[] value() default {};
    }

    public static byte[] hmac(String secret, String msg) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hmacHex(String secret, String msg) {
        return HexFormat.of().formatHex(hmac(secret, msg));
    }

    /** Minimal HS256 JWT; enough for this service and no extra dependency to explain. */
    @Component
    public static class Jwt {
        private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
        private final String secret;
        private final ObjectMapper om;

        public Jwt(@Value("${tapri.jwt-secret}") String secret, ObjectMapper om) {
            this.secret = secret;
            this.om = om;
        }

        public String sign(UUID id, String role) {
            String head = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            String payload = B64.encodeToString(om.writeValueAsBytes(Map.of(
                    "sub", id.toString(), "role", role, "exp", Instant.now().plusSeconds(7 * 86400).getEpochSecond())));
            String signed = head + "." + payload;
            return signed + "." + B64.encodeToString(hmac(secret, signed));
        }

        public User verify(String token) {
            try {
                String[] p = token.split("\\.");
                if (p.length != 3) throw new IllegalArgumentException();
                byte[] expected = hmac(secret, p[0] + "." + p[1]);
                if (!MessageDigest.isEqual(expected, Base64.getUrlDecoder().decode(p[2]))) throw new IllegalArgumentException();
                JsonNode n = om.readTree(Base64.getUrlDecoder().decode(p[1]));
                if (n.get("exp").asLong() < Instant.now().getEpochSecond()) throw new IllegalArgumentException();
                return new User(UUID.fromString(n.get("sub").asString()), n.get("role").asString());
            } catch (RuntimeException e) {
                throw new AppException(401, "UNAUTHENTICATED", "Invalid or expired token");
            }
        }
    }

    @Component
    static class Interceptor implements HandlerInterceptor {
        private final Jwt jwt;

        Interceptor(Jwt jwt) {
            this.jwt = jwt;
        }

        @Override
        public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
            if (!(handler instanceof HandlerMethod hm)) return true;
            Required r = hm.getMethodAnnotation(Required.class);
            if (r == null) return true;
            String h = req.getHeader("Authorization");
            String token = (h != null && h.startsWith("Bearer ")) ? h.substring(7) : req.getParameter("token");
            if (token == null || token.isBlank()) throw new AppException(401, "UNAUTHENTICATED", "Missing bearer token");
            User u = jwt.verify(token);
            if (r.value().length > 0 && !Set.of(r.value()).contains(u.role())) {
                throw new AppException(403, "FORBIDDEN", "Requires role: " + String.join(" or ", r.value()));
            }
            req.setAttribute("user", u);
            return true;
        }
    }

    @Configuration
    static class Wiring implements WebMvcConfigurer {
        private final Interceptor interceptor;

        Wiring(Interceptor interceptor) {
            this.interceptor = interceptor;
        }

        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(interceptor).addPathPatterns("/api/**");
        }
    }
}
