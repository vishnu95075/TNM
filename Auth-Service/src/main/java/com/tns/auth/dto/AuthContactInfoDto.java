package com.tns.auth.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Map;

@ConfigurationProperties(prefix = "auth")
@Getter
@Setter
public class AuthContactInfoDto {
    private String description;
    private Map<String,String> contactDetails;
    private List<String> onCallSupport;
}
