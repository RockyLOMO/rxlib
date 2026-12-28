package org.rx.codec;

import com.amazon.corretto.crypto.provider.AmazonCorrettoCryptoProvider;
import com.amazon.corretto.crypto.provider.SelfTestStatus;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import java.security.GeneralSecurityException;
import java.security.Provider;
import java.util.Locale;

/**
 * Shared JCE factory backed by native AWS-LC/BoringSSL ({@link AmazonCorrettoCryptoProvider}) on
 * Linux x86_64, with transparent fallback to the default JDK JCE provider on unsupported platforms,
 * load/self-test failures, or when {@code -Dapp.net.nativeCrypto=false}.
 * <p>
 * Never registers globally via {@link java.security.Security#insertProviderAt(Provider, int)} so
 * TLS, SSHD, H2, and unrelated JCA callers remain completely unaffected.
 */
@Slf4j
public final class NativeCrypto {
    public static final String PROP_NATIVE_CRYPTO = "app.net.nativeCrypto";
    public static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    public static final String HMAC_SHA256_ALGORITHM = "HmacSHA256";

    private static final class Holder {
        static final Provider PROVIDER = resolveProvider();
    }

    private NativeCrypto() {
    }

    /**
     * Eagerly initializes and self-tests the native provider during process startup so the first
     * handshake never stalls a 1-vCPU Netty EventLoop thread.
     */
    public static void warmup() {
        Provider ignored = Holder.PROVIDER;
        if (ignored != null) {
            log.debug("NativeCrypto warmup complete: {}", ignored.getName());
        }
    }

    public static Provider provider() {
        return Holder.PROVIDER;
    }

    public static boolean isNativeActive() {
        return Holder.PROVIDER != null;
    }

    public static String providerName() {
        Provider p = Holder.PROVIDER;
        return p != null ? p.getName() : "JDK";
    }

    public static Cipher newAesGcmCipher() throws GeneralSecurityException {
        Provider p = Holder.PROVIDER;
        return p != null ? Cipher.getInstance(AES_GCM_TRANSFORMATION, p) : Cipher.getInstance(AES_GCM_TRANSFORMATION);
    }

    public static Cipher newJdkAesGcmCipher() throws GeneralSecurityException {
        return Cipher.getInstance(AES_GCM_TRANSFORMATION);
    }

    public static Mac newHmacSha256() throws GeneralSecurityException {
        Provider p = Holder.PROVIDER;
        return p != null ? Mac.getInstance(HMAC_SHA256_ALGORITHM, p) : Mac.getInstance(HMAC_SHA256_ALGORITHM);
    }

    public static Mac newJdkHmacSha256() throws GeneralSecurityException {
        return Mac.getInstance(HMAC_SHA256_ALGORITHM);
    }

    static boolean isSupportedPlatform(String osName, String osArch) {
        if (osName == null || osArch == null) {
            return false;
        }
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        return os.contains("linux") && ("amd64".equals(arch) || "x86_64".equals(arch));
    }

    private static Provider resolveProvider() {
        if (!Boolean.parseBoolean(System.getProperty(PROP_NATIVE_CRYPTO, "true"))) {
            log.info("NativeCrypto disabled via -D{}=false; using JDK default JCE", PROP_NATIVE_CRYPTO);
            return null;
        }
        String osName = System.getProperty("os.name", "");
        String osArch = System.getProperty("os.arch", "");
        if (!isSupportedPlatform(osName, osArch)) {
            log.debug("NativeCrypto skipped on unsupported platform os={} arch={}; using JDK default JCE",
                    osName, osArch);
            return null;
        }
        try {
            AmazonCorrettoCryptoProvider accp = AmazonCorrettoCryptoProvider.INSTANCE;
            Throwable loadError = accp.getLoadingError();
            if (loadError != null) {
                log.warn("NativeCrypto ACCP native load failed ({}), falling back to JDK default JCE",
                        loadError.toString());
                return null;
            }
            SelfTestStatus status = accp.getSelfTestStatus();
            if (status == SelfTestStatus.FAILED) {
                log.warn("NativeCrypto ACCP self-test failed, falling back to JDK default JCE");
                return null;
            }
            // Verify JCE provider JAR signature and required algorithm availability up front.
            Cipher.getInstance(AES_GCM_TRANSFORMATION, accp);
            Mac.getInstance(HMAC_SHA256_ALGORITHM, accp);
            log.info("NativeCrypto enabled: provider={} version={} awsLc={} selfTest={}",
                    accp.getName(), accp.getVersionStr(), accp.getAwsLcVersionStr(), accp.getSelfTestStatus());
            return accp;
        } catch (Throwable e) {
            log.warn("NativeCrypto unavailable, falling back to JDK default JCE: {}", e.toString());
            return null;
        }
    }
}
