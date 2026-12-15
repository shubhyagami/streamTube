package com.ytstream.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

@ControllerAdvice
public class GlobalModelAttributes {

    @Value("${app.brand.name:CYBER//STREAM}")
    private String brandName;

    @Value("${app.brand.tagline:STREAMTUBE // 16-BIT}")
    private String brandTagline;

    @ModelAttribute("brandName")
    public String brandName() {
        return brandName;
    }

    @ModelAttribute("brandTagline")
    public String brandTagline() {
        return brandTagline;
    }
}
