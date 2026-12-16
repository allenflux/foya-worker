package com.foya.worker.web;

import io.swagger.v3.oas.annotations.Hidden;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

@Hidden
@RestController
final class LoginPage {
    private final String page;
    private final String stylesheet;

    LoginPage() throws IOException {
        page = new ClassPathResource("web/login.html").getContentAsString(StandardCharsets.UTF_8);
        stylesheet = new ClassPathResource("web/login.css").getContentAsString(StandardCharsets.UTF_8);
    }

    @GetMapping(value = "/login", produces = "text/html;charset=UTF-8")
    String login(CsrfToken csrf, @RequestParam(required = false) String error) {
        return page.replace("{{csrf}}", HtmlUtils.htmlEscape(csrf.getToken()))
                .replace("{{error}}", error == null ? "" : "账号或密码错误 / Invalid credentials");
    }

    @GetMapping(value = "/login.css", produces = "text/css;charset=UTF-8")
    String stylesheet() { return stylesheet; }
}
