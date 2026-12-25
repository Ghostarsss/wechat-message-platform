package com.wxplatform.ai;

import com.wxplatform.common.ApiException;
import com.wxplatform.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Encrypts the AI key and mail passwords stored in MySQL (AES-256-GCM). The master key comes from
 * APP_SECRET_KEY (base64, 32 bytes) or from a file that is created on first
 * use, so a database copy alone does not reveal the AI key.
 */
@Component
public class SecretVault {

    private static final Logger log = LoggerFactory.getLogger(SecretVault.class);
    private static final int IV_BYTES = 12;
    private static final int KEY_BYTES = 32;

    private final AppProperties properties;
    private final SecureRandom random = new SecureRandom();
    private SecretKeySpec key;

    public SecretVault(AppProperties properties) {
        this.properties = properties;
    }

    public String encrypt(String secret) {
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, masterKey(true), new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder encoder = Base64.getEncoder();
            return encoder.encodeToString(iv) + "." + encoder.encodeToString(encrypted);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot encrypt secret", e);
        }
    }

    public String decrypt(String stored) {
        try {
            String[] parts = stored.split("\\.");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, masterKey(false),
                    new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0])));
            return new String(cipher.doFinal(Base64.getDecoder().decode(parts[1])),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            throw new ApiException(500, "SECRET_UNREADABLE",
                    "无法读取已保存的密钥，加密密钥可能已更换，请重新填写");
        }
    }

    private synchronized SecretKeySpec masterKey(boolean create) {
        if (key == null) {
            byte[] bytes = load(create);
            if (bytes.length != KEY_BYTES) {
                throw new ApiException(500, "SECRET_KEY_INVALID", "加密密钥应为 32 字节的 Base64 内容");
            }
            key = new SecretKeySpec(bytes, "AES");
        }
        return key;
    }

    private byte[] load(boolean create) {
        String configured = properties.getSecretKey();
        if (configured != null && !configured.isBlank()) {
            try {
                return Base64.getDecoder().decode(configured.trim());
            } catch (IllegalArgumentException e) {
                return new byte[0];
            }
        }
        Path file = Path.of(properties.getSecretFile()).toAbsolutePath().normalize();
        try {
            if (Files.notExists(file)) {
                if (!create) {
                    throw new ApiException(500, "SECRET_KEY_MISSING",
                            "找不到加密密钥文件，请恢复原文件或重新填写密钥");
                }
                byte[] fresh = new byte[KEY_BYTES];
                random.nextBytes(fresh);
                Files.createDirectories(file.getParent());
                if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Files.createFile(file, PosixFilePermissions.asFileAttribute(
                            PosixFilePermissions.fromString("rw-------")));
                    Files.write(file, fresh);
                } else {
                    Files.write(file, fresh, StandardOpenOption.CREATE_NEW);
                }
                log.info("created secret key file {}", file);
            }
            return Files.readAllBytes(file);
        } catch (IOException e) {
            log.error("cannot access secret key file {}: {}", file, e.toString());
            throw new ApiException(500, "SECRET_KEY_UNAVAILABLE", "无法读写加密密钥文件，请检查目录权限");
        }
    }
}
