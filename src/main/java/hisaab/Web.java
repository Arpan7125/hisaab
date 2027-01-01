package hisaab;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/** What the API and the demo share. */
@RestControllerAdvice
public class Web {
    private static final int LONGEST = 10_000;

    public static String body(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(LONGEST + 1);
        if (bytes.length > LONGEST) {
            throw new Invalid("This is too long.");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public static ResponseEntity<?> error(int status, String text) {
        return ResponseEntity.status(status).body(Map.of("error", text));
    }

    @ExceptionHandler
    ResponseEntity<?> invalid(Invalid e) {
        return error(400, e.getMessage());
    }

    @ExceptionHandler
    ResponseEntity<?> conflict(Conflict e) {
        return error(409, e.getMessage());
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<?> away(Exception e) {
        LoggerFactory.getLogger(Web.class).warn("The books cannot be read", e);
        return error(503, "The books cannot be read right now. Try again later.");
    }

    @RestController
    @Profile("!demo")
    static class Health {
        @GetMapping("/health")
        Map<String, Boolean> health() {
            return Map.of("ok", true);
        }
    }

    /** Lets nobody in without the key. */
    @Component
    @Profile("!demo")
    static class Key extends OncePerRequestFilter {
        private final byte[] expected;

        Key(@Value("${hisaab.key}") String key) {
            if (key.length() < 20) {
                throw new IllegalStateException("Set HISAAB_KEY to a random text of at least 20 characters.");
            }
            expected = ("Bearer " + key).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String given = request.getHeader("Authorization");
            if (request.getRequestURI().equals("/health")
                    || given != null && MessageDigest.isEqual(expected, given.getBytes(StandardCharsets.UTF_8))) {
                chain.doFilter(request, response);
                return;
            }
            response.setStatus(401);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":\"This needs the key.\"}");
        }
    }
}
