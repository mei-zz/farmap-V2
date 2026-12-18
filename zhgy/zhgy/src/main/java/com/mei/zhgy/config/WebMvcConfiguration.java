package com.mei.zhgy.config;

import com.mei.zhgy.interceptor.JwtTokenInterceptor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@Slf4j
public class WebMvcConfiguration implements WebMvcConfigurer {
    
    @Autowired
    private JwtTokenInterceptor jwtTokenInterceptor;

    @Value("${zhgy.upload.dir:./uploads}")
    private String uploadDir;

    @Value("${farmap.cors.allowed-origins:*}")
    private String corsAllowedOrigins;

    @Value("${farmap.swagger.enabled:true}")
    private boolean swaggerEnabled;
    
    /**
     * 注册自定义拦截器
     * @param registry 拦截器注册器
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        log.info("开始注册自定义拦截器...");
        var registration = registry.addInterceptor(jwtTokenInterceptor)
                .addPathPatterns("/ai-model/**") // 拦截AI模型相关路径
                .addPathPatterns("/farm/**")     // 拦截农场相关路径
                .addPathPatterns("/user/**")     // 拦截用户相关路径
                .addPathPatterns("/expert/**")   // 拦截专家相关路径
                .addPathPatterns("/weather/**")  // 拦截天气相关路径
                .addPathPatterns("/monitor/**")  // 摄像头预览与抓拍
                .addPathPatterns("/diagnosis/**") // 拦截结构化多模态诊断
                .addPathPatterns("/diagnoses/**") // 拦截稳定诊断快照读取
                .addPathPatterns("/api/diagnoses/**") // 前端 /api 基路径兼容
                .addPathPatterns("/api/agent/**") // Agent provenance must use an authenticated Diagnosis context
                .addPathPatterns("/api/v2/agentd/**") // User document upload, Overlay KG, and SSE lifecycle endpoints
                .addPathPatterns("/api/copilot/**") // Copilot routing must resolve within the authenticated owner scope
                .addPathPatterns("/api/operations/**") // Operations reads and lifecycle commands require ownership context
                .addPathPatterns("/api/expert-review/**") // Legacy Expert Review compatibility boundary
                .addPathPatterns("/api/expert-reviews/**") // Structured Expert Review V2
                .addPathPatterns("/api/historical-case-candidates/**") // Candidate reads and eligibility commands
                .addPathPatterns("/api/historical-cases/**") // Historical case retrieval and ingestion require authentication
                .addPathPatterns("/api/knowledge/**") // Knowledge source/document/version boundary
                .addPathPatterns("/api/admin/knowledge/**") // Administrator-curated knowledge ingestion boundary
                .addPathPatterns("/api/runtime/admin/**")
                .addPathPatterns("/api/maturity/**")
                .addPathPatterns("/api/farms/**") // Real farm/field context boundary
                .addPathPatterns("/api/fields/**") // Server assembled field context
                .excludePathPatterns("/api/copilot/guest/chat") // Isolated public chat only
                .excludePathPatterns("/monitor/live/**") // Short-lived opaque playback sessions for browser iframe
                .excludePathPatterns("/monitor/live-assets/**") // Static EZUIKit decoder assets proxied same-origin for Worker playback
                .excludePathPatterns("/api/v2/agentd/uploads/media-blob") // Signed HMAC query auth for browser <img> rendering in local COS fallback mode
                .excludePathPatterns("/user/login")  // 放行登录接口
                .excludePathPatterns("/user/register")  // 放行注册接口
                .excludePathPatterns("/user/validate-token");  // 放行token验证接口
        if (swaggerEnabled) {
            registration.excludePathPatterns("/doc.html", "/webjars/**", "/swagger-resources/**", "/v2/api-docs");
        }
        log.info("自定义拦截器注册完成");
    }
    
    /**
     * 配置跨域支持
     * @param registry 跨域注册器
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        log.info("开始注册跨域配置...");
        String[] origins = java.util.Arrays.stream((corsAllowedOrigins == null ? "*" : corsAllowedOrigins).split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
        if (origins.length == 0) origins = new String[]{"*"};
        registry.addMapping("/**") // 所有路径都支持跨域
                .allowedOriginPatterns(origins) // 可通过 FARMAP_CORS_ALLOWED_ORIGINS 收紧生产域名
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS") // 允许的请求方法
                .allowedHeaders("*") // 允许所有请求头
                .allowCredentials(true) // 允许携带凭证
                .maxAge(3600); // 预检请求的有效期（秒）
        log.info("跨域配置注册完成");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String location = "file:" + new java.io.File(uploadDir).getAbsolutePath() + java.io.File.separator;
        registry.addResourceHandler("/uploads/**").addResourceLocations(location);
    }
}

