package com.artivisi.paymentgateway.config;

import jakarta.servlet.http.HttpServletRequest;

/**
 * The path a security filter must decide on.
 *
 * <p>{@code getRequestURI()} is the raw request line, while Spring routes on the decoded path. A
 * filter that compares the raw form is skipped by {@code /api/bank/d%65mo}, which still reaches the
 * controller at {@code /api/bank/demo}. The container's servlet path and path info are decoded,
 * normalised and stripped of path parameters, so every spelling of a path compares equal here.
 */
final class RequestPath {

    private RequestPath() {
    }

    static String of(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }
}
