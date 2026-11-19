package com.artivisi.paymentgateway.adapter.snap;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/** Lets a SNAP adapter's handler take {@link SnapGuard.Headers} as a parameter, read from the request headers. */
@Configuration
public class SnapWebConfig implements WebMvcConfigurer {

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType() == SnapGuard.Headers.class;
            }

            @Override
            public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mav,
                                          NativeWebRequest request, WebDataBinderFactory binders) {
                return new SnapGuard.Headers(request.getHeader("Authorization"), request.getHeader("X-TIMESTAMP"),
                        request.getHeader("X-SIGNATURE"), request.getHeader("X-PARTNER-ID"),
                        request.getHeader("X-EXTERNAL-ID"), request.getHeader("CHANNEL-ID"));
            }
        });
    }
}
