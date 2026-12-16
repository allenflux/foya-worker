package com.foya.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foya.worker.web.ConfigurationController;
import com.foya.worker.web.HourlyController;
import com.foya.worker.web.JsonBodyResolver;
import com.foya.worker.web.PageController;
import com.foya.worker.web.ReportController;
import com.foya.worker.web.RequestPolicy;
import java.time.Clock;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Import({ConfigurationController.class, ReportController.class, HourlyController.class, TaskController.class,
        PageController.class, ApiErrors.class})
public class WebModule implements WebMvcConfigurer {
    private final ObjectMapper mapper;

    public WebModule(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Bean
    RequestPolicy requestPolicy(ServerProperties server) {
        return new RequestPolicy(mapper, server.getAddress() != null && server.getAddress().isLoopbackAddress());
    }

    @Bean
    TaskQueryService taskQueryService() {
        return new TaskQueryService();
    }

    @Bean(destroyMethod = "close")
    BerniniMonitor berniniMonitor(TaskQueryService queries) {
        return new BerniniMonitor(queries, Clock.systemUTC());
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new JsonBodyResolver(mapper));
    }
}
