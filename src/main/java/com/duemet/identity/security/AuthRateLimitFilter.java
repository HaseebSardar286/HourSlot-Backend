package com.duemet.identity.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Simple in-memory rate limit for auth endpoints (per client IP).
 * Enough for MVP protection against brute-force / email bombing.
 */
@Component
public class AuthRateLimitFilter extends OncePerRequestFilter {

    private static final int MAX_REQUESTS = 20;
    private static final int MAX_WRITES = 30;
    private static final int MAX_MENTION_SEARCH = 60;
    private static final long WINDOW_MS = 60_000L;

    private final Map<String, Deque<Long>> hitsByIp = new ConcurrentHashMap<>();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return group(request) == null;
    }

    /** Which limit applies: sign-in, uploads and community writes, or mention search; null = not limited. */
    private static String group(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return null;
        }
        if (path.startsWith("/api/auth/")) {
            return "auth";
        }
        if (path.startsWith("/api/community/mentions")) {
            return "mentions";
        }
        boolean write = "POST".equalsIgnoreCase(request.getMethod()) || "PUT".equalsIgnoreCase(request.getMethod());
        if (write && (path.startsWith("/api/community/")
                || path.contains("/upload") || path.endsWith("/media") || path.contains("/documents"))) {
            return "writes";
        }
        return null;
    }

    private static int limitFor(String group) {
        return switch (group) {
            case "writes" -> MAX_WRITES;
            case "mentions" -> MAX_MENTION_SEARCH;
            default -> MAX_REQUESTS;
        };
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String group = group(request);
        String ip = group + ":" + clientIp(request);
        long now = Instant.now().toEpochMilli();
        Deque<Long> hits = hitsByIp.computeIfAbsent(ip, k -> new ArrayDeque<>());

        synchronized (hits) {
            prune(hits, now);
            if (hits.size() >= limitFor(group)) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"message\":\"Too many requests. Try again in a minute.\"}");
                return;
            }
            hits.addLast(now);
        }

        filterChain.doFilter(request, response);
    }

    /** Drop idle IPs so the map cannot grow without bound. */
    @Scheduled(fixedDelay = WINDOW_MS)
    void evictIdle() {
        long now = Instant.now().toEpochMilli();
        hitsByIp.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                prune(e.getValue(), now);
                return e.getValue().isEmpty();
            }
        });
    }

    private static void prune(Deque<Long> hits, long now) {
        Iterator<Long> it = hits.iterator();
        while (it.hasNext()) {
            Long ts = it.next();
            if (ts == null || now - ts > WINDOW_MS) {
                it.remove();
            } else {
                break;
            }
        }
    }

    private static String clientIp(HttpServletRequest request) {
        // Do not read X-Forwarded-For here: any client can set it. Behind a trusted proxy, enable
        // server.forward-headers-strategy (FORWARD_HEADERS_STRATEGY=native) so Spring resolves it into getRemoteAddr().
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }
}
