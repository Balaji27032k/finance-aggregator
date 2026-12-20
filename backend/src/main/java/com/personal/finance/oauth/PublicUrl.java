package com.personal.finance.oauth;

import com.personal.finance.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/** The address clients use to reach this server: the configured public URL, else the one the request arrived on. */
@Component
public class PublicUrl {

    private final String configured;

    public PublicUrl(AppProperties properties) {
        String url = properties.mcp() == null ? null : properties.mcp().publicUrl();
        this.configured = url == null || url.isBlank() ? null : strip(url.trim());
    }

    public String base(HttpServletRequest request) {
        if (configured != null) {
            return configured;
        }
        int port = request.getServerPort();
        boolean standard = port <= 0 || (request.getScheme().equals("https") && port == 443) || (request.getScheme().equals("http") && port == 80);
        return request.getScheme() + "://" + request.getServerName() + (standard ? "" : ":" + port);
    }

    private static String strip(String url) {
        return url.endsWith("/") ? strip(url.substring(0, url.length() - 1)) : url;
    }
}
