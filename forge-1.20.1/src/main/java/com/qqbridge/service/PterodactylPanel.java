package com.qqbridge.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 翼龙面板 (Pterodactyl) 客户端 API 封装。
 * 文档：https://pterodactyl.io/api/application/... （客户端 API：/api/client/...）
 * 重启：POST /api/client/servers/{identifier}/power  body {"signal":"restart"}
 */
public class PterodactylPanel {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /**
     * 请求面板重启服务器。
     *
     * @return "OK" 开头表示成功；否则为错误描述。
     */
    public static String restart(String baseUrl, String apiKey, String identifier) throws Exception {
        String endpoint = stripTrailingSlash(baseUrl) + "/api/client/servers/" + identifier + "/power";
        String body = "{\"signal\":\"restart\"}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        int code = response.statusCode();
        if (code >= 200 && code < 300) {
            return "OK (http " + code + ")";
        }
        String respBody = response.body();
        String detail = respBody == null ? "" : respBody.replaceAll("\\s+", " ").trim();
        if (detail.length() > 200) {
            detail = detail.substring(0, 200);
        }
        return "HTTP " + code + (detail.isEmpty() ? "" : ": " + detail);
    }

    private static String stripTrailingSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
