package com.accoffice.common.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;

    public JwtAuthFilter(JwtTokenProvider jwtTokenProvider) {
        this.jwtTokenProvider = jwtTokenProvider;
    }

    /**
     * Skip JWT re-authentication for ASYNC and ERROR dispatches.
     * SseEmitter callbacks arrive on a worker thread as ASYNC dispatches that carry no Authorization
     * header. Without this guard Spring Security clears the SecurityContext and returns 403 when
     * the response is being written, causing ChunkedEncodingError on the client side.
     * Authentication was already established on the original REQUEST dispatch.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        jakarta.servlet.DispatcherType type = request.getDispatcherType();
        return type == jakarta.servlet.DispatcherType.ASYNC
                || type == jakarta.servlet.DispatcherType.ERROR;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            try {
                UserPrincipal principal = jwtTokenProvider.parseToken(token);
                var auth = new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
                SecurityContextHolder.getContext().setAuthentication(auth);
            } catch (io.jsonwebtoken.JwtException | IllegalArgumentException ignored) {
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }
}
