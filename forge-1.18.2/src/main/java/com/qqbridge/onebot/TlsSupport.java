package com.qqbridge.onebot;

import com.mojang.logging.LogUtils;
import com.qqbridge.config.ModConfig;
import org.slf4j.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;

/**
 * wss:// 连接所需的 TLS 支持（v1.4.4 / v2.0.4 新增）。
 * <p>
 * 樱花 frp 的「自动 HTTPS」使用自签证书，Java 默认不信任，会报
 * PKIX path building failed。两种解法（配置里二选一）：
 * <ul>
 *   <li>{@code tlsCaFile}：指定一张 PEM 证书（例如樱花隧道的自签证书），
 *       连接只信任这张证书（相当于证书固定），安全性好；</li>
 *   <li>{@code tlsInsecureSkipVerify}：跳过证书与主机名校验（方便但降低安全性，
 *       仅在自签证书且不想管证书时使用）。</li>
 * </ul>
 * 两个都未配置时返回 null，行为与之前完全一致（使用 JVM 默认信任库）。
 */
public final class TlsSupport {

    private static final Logger LOGGER = LogUtils.getLogger();

    private TlsSupport() {
    }

    /** 返回自定义 SSLContext；不需要时返回 null（使用默认行为）。 */
    public static SSLContext build(ModConfig config) {
        try {
            if (config.tlsInsecureSkipVerify) {
                LOGGER.warn("[QQBridge] 已启用 tlsInsecureSkipVerify：将跳过 TLS 证书与主机名校验（存在中间人风险，请仅在自签证书场景使用）");
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{TRUST_ALL}, new java.security.SecureRandom());
                return ctx;
            }
            String caFile = config.tlsCaFile;
            if (caFile != null && !caFile.isBlank()) {
                Path path = Path.of(caFile.trim());
                if (!path.isAbsolute()) {
                    path = Path.of(System.getProperty("user.dir", ".")).resolve(path).normalize();
                }
                if (!Files.exists(path)) {
                    LOGGER.error("[QQBridge] tlsCaFile 指定的证书文件不存在: {}", path);
                    return null;
                }
                try (InputStream in = Files.newInputStream(path)) {
                    CertificateFactory cf = CertificateFactory.getInstance("X.509");
                    Collection<? extends Certificate> certs = cf.generateCertificates(in);
                    KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                    ks.load(null, null);
                    int i = 0;
                    for (Certificate c : certs) {
                        ks.setCertificateEntry("qqbridge-extra-" + (i++), c);
                    }
                    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                    tmf.init(ks);
                    SSLContext ctx = SSLContext.getInstance("TLS");
                    ctx.init(null, tmf.getTrustManagers(), new java.security.SecureRandom());
                    LOGGER.info("[QQBridge] 已加载自定义信任证书 {}（共 {} 张），wss 连接只信任这些证书", path, i);
                    return ctx;
                }
            }
        } catch (Exception e) {
            LOGGER.error("[QQBridge] 构建自定义 TLS 上下文失败，将回退到默认校验", e);
        }
        return null;
    }

    /** 与自定义 SSLContext 配套的 SSLParameters（跳过证书校验时同时关闭主机名校验）。 */
    public static SSLParameters parameters(ModConfig config) {
        if (config.tlsInsecureSkipVerify) {
            SSLParameters p = new SSLParameters();
            p.setEndpointIdentificationAlgorithm(null);
            // 强制 HTTP/1.1：WebSocket 升级依赖它，某些 frp 节点协商 h2 后会握手失败
            try {
                p.setApplicationProtocols(new String[]{"http/1.1"});
            } catch (Throwable ignored) {
            }
            return p;
        }
        return null;
    }

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };
}
