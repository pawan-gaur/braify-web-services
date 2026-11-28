package com.braify.config;

import com.braify.security.FeatureAccessInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final FeatureAccessInterceptor featureAccessInterceptor;
    private final com.braify.security.SetupRequiredInterceptor setupRequiredInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(setupRequiredInterceptor).addPathPatterns("/api/**");
        registry.addInterceptor(featureAccessInterceptor).addPathPatterns("/api/**");
    }
}
