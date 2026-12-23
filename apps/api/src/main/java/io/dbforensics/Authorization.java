package io.dbforensics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Checks every /api/v1 handler's {@link Policy.Requires} action against the caller's role before the handler runs.
 * A handler with no annotation is refused, so a new endpoint cannot ship unprotected by accident.
 */
@Configuration
class Authorization implements WebMvcConfigurer {
    private static final Logger log = LoggerFactory.getLogger(Authorization.class);

    private final Tenants tenants;
    private final SecurityLog security;
    private final Policy policy;

    Authorization(Tenants tenants, SecurityLog security, Policy policy) {
        this.tenants = tenants;
        this.security = security;
        this.policy = policy;
    }

    @Override
    public void addInterceptors(InterceptorRegistry r) {
        r.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
                DbScope.clear();
                if (!(handler instanceof HandlerMethod hm)) return true; // not a controller (static resource, 404)
                DbScope.set(check(req, hm)); // database rows of the caller's organisation only (row-level security)
                return true;
            }

            @Override
            public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
                DbScope.clear();
            }
        }).addPathPatterns("/api/v1/**").excludePathPatterns("/api/v1/auth/**");
    }

    /** Returns the caller's organisation (null before they have one). */
    private java.util.UUID check(HttpServletRequest req, HandlerMethod hm) {
        Policy.Requires need = hm.getMethodAnnotation(Policy.Requires.class);
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        Tenants.Caller c = tenants.caller(a);
        if (need == null) {
            log.error("handler {} has no @Requires; refusing", hm.getShortLogMessage());
            security.denied(c.org(), c.id(), req.getRemoteAddr(), "(none declared)", req.getRequestURI());
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not permitted");
        }
        if (c.org() == null && !need.orgOptional())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "create an organisation first");
        if (!policy.allows(c.subject(), need.value())) {
            security.denied(c.org(), c.id(), req.getRemoteAddr(), need.value(), req.getRequestURI());
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not permitted: " + need.value());
        }
        return c.org();
    }

    /** Clears the database scope around every request, including those the interceptor does not see (/auth, errors). */
    @Bean
    static jakarta.servlet.Filter dbScopeReset() {
        return (request, response, chain) -> {
            DbScope.clear();
            try {
                chain.doFilter(request, response);
            } finally {
                DbScope.clear();
            }
        };
    }

    @Bean // static: this configuration class itself depends on the Policy bean
    static Policy policy(Props p) {
        Props.Policy cfg = p.policy();
        String engine = cfg == null || cfg.engine() == null || cfg.engine().isBlank() ? "builtin" : cfg.engine();
        return switch (engine) {
            case "builtin" -> new Policy.Builtin(Policy.Data.load());
            case "opa" -> {
                if (cfg.opaUrl() == null || cfg.opaUrl().isBlank())
                    throw new IllegalStateException("dbf.policy.opa-url is required when dbf.policy.engine=opa");
                yield new Policy.Opa(cfg.opaUrl());
            }
            default -> throw new IllegalStateException("dbf.policy.engine must be builtin or opa, not " + engine);
        };
    }
}
