package com.ytstream.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
public class RequestLoggingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();
        String query = request.getQueryString();
        String fullUri = query != null ? uri + "?" + query : uri;
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (!uri.startsWith("/css/") && !uri.startsWith("/js/")) {
                log.info("HTTP {} {} -> {} [from={} host={}]",
                        request.getMethod(),
                        fullUri,
                        response.getStatus(),
                        request.getRemoteAddr(),
                        request.getHeader("Host"));
            }
        }
    }
}
