package hisaab.demo;

import hisaab.Invalid;
import hisaab.Ledger;
import hisaab.Money;
import hisaab.Payment;
import hisaab.Web;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.function.Predicate;

@RestController
@Profile("demo")
class Demo implements WebMvcConfigurer {
    private final Rooms rooms;
    private final Ledger ledger;
    private final int hops;

    Demo(Rooms rooms, Ledger ledger, @Value("${hisaab.proxy-hops:0}") int hops) {
        this.rooms = rooms;
        this.ledger = ledger;
        this.hops = hops;
    }

    /** Without its books in memory the demo is of no use, so the host should start it again. */
    @GetMapping("/health")
    Map<String, Boolean> health() {
        ledger.account(Ledger.BANK);
        return Map.of("ok", true);
    }

    @PostMapping("/demo/rooms")
    ResponseEntity<?> open(HttpServletRequest request, @RequestParam(required = false) String instead) {
        return ResponseEntity.status(201).body(rooms.open(visitor(request), instead).state());
    }

    @GetMapping("/demo/rooms/{id}")
    ResponseEntity<?> state(@PathVariable String id) {
        return with(id, r -> true);
    }

    @PostMapping("/demo/rooms/{id}/payments")
    ResponseEntity<?> pay(@PathVariable String id, HttpServletRequest request) throws IOException {
        var json = Payment.parse(Web.body(request));
        int from = person(Payment.text(json, "from"));
        int to = person(Payment.text(json, "to"));
        long paise = Money.paise(Payment.text(json, "amount"));
        return with(id, r -> r.pay(from, to, paise));
    }

    @PostMapping("/demo/rooms/{id}/trouble/{kind}")
    ResponseEntity<?> trouble(@PathVariable String id, @PathVariable String kind) {
        return with(id, r -> r.trouble(kind));
    }

    private ResponseEntity<?> with(String id, Predicate<Room> what) {
        var room = rooms.find(id);
        if (room.isEmpty()) {
            return Web.error(404, "These books are closed.");
        }
        if (!what.test(room.get())) {
            return Web.error(409, "One moment, the last one is still on its way.");
        }
        var state = room.get().state();
        return state == null ? Web.error(404, "These books are closed.") : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(state);
    }

    private static int person(String name) {
        int i = Room.NAMES.indexOf(name);
        if (i < 0) {
            throw new Invalid("There is nobody called that.");
        }
        return i;
    }

    @ExceptionHandler
    ResponseEntity<?> full(Rooms.Full e) {
        return Web.error(e.status, e.getMessage());
    }

    /** Behind a proxy the visitor's address is in a header, counted from the right because visitors can add to the left. */
    String visitor(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        String header = String.join(",", Collections.list(request.getHeaders("X-Forwarded-For")));
        if (hops > 0 && !header.isBlank()) {
            String[] all = header.split(",");
            address = all[Math.max(0, all.length - hops)].trim();
        }
        // One IPv6 customer usually has a whole /64.
        try {
            byte[] bytes = address.contains(":") && address.matches("[0-9a-fA-F:.]+") ? java.net.InetAddress.getByName(address).getAddress() : null;
            return bytes != null && bytes.length == 16 ? java.util.HexFormat.of().formatHex(bytes, 0, 8) : address;
        } catch (java.net.UnknownHostException e) {
            return address;
        }
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/*.html", "/*.css", "/*.js", "/*.svg").addResourceLocations("classpath:/web/")
                .setCacheControl(CacheControl.noCache());
    }

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    @Component
    @Profile("demo")
    static class Headers extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            response.setHeader("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; "
                    + "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Referrer-Policy", "no-referrer");
            chain.doFilter(request, response);
        }
    }
}
