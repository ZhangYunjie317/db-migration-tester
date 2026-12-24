package com.dbmigration.tester.util;

import com.dbmigration.tester.config.MigrationProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.annotation.PostConstruct;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

@Service
public class CryptoService {

  private static final int KEY_BYTES = 16;
  private static final int IV_BYTES = 12;
  private static final int GCM_TAG_BITS = 128;

  private final MigrationProperties properties;
  private final SecureRandom secureRandom = new SecureRandom();
  private volatile byte[] key;

  public CryptoService(MigrationProperties properties) {
    this.properties = properties;
  }

  @PostConstruct
  public void init() {
    ensureKeyLoaded();
  }

  private byte[] ensureKeyLoaded() {
    byte[] current = this.key;
    if (current != null) {
      return current;
    }
    synchronized (this) {
      if (this.key != null) {
        return this.key;
      }
      Path root = properties.getRootPath();
      Path keyPath = root.resolve("local.key");
      try {
        Files.createDirectories(root);
        if (!Files.exists(keyPath)) {
          byte[] generated = new byte[KEY_BYTES];
          secureRandom.nextBytes(generated);
          Files.write(keyPath, generated, StandardOpenOption.CREATE_NEW);
        }
        FileSecurityUtil.restrictToOwner(keyPath);
        byte[] loaded = Files.readAllBytes(keyPath);
        JsonUtil.require(loaded.length == KEY_BYTES, "密钥无效");
        this.key = loaded;
        return this.key;
      } catch (IOException e) {
        throw new IllegalStateException("加载本地密钥失败: " + e.getMessage(), e);
      }
    }
  }

  public String encrypt(String plaintext) {
    if (plaintext == null) {
      plaintext = "";
    }
    try {
      byte[] k = ensureKeyLoaded();
      byte[] iv = new byte[IV_BYTES];
      secureRandom.nextBytes(iv);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
      byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
      ByteArrayOutputStream out = new ByteArrayOutputStream(IV_BYTES + encrypted.length);
      out.write(iv);
      out.write(encrypted);
      return Base64.getEncoder().encodeToString(out.toByteArray());
    } catch (Exception e) {
      throw new IllegalStateException("加密失败: " + e.getMessage(), e);
    }
  }

  public String decrypt(String ciphertext) {
    if (ciphertext == null || ciphertext.isEmpty()) {
      return "";
    }
    try {
      byte[] k = ensureKeyLoaded();
      byte[] raw = Base64.getDecoder().decode(ciphertext);
      JsonUtil.require(raw.length >= IV_BYTES, "密文格式无效");
      byte[] iv = Arrays.copyOf(raw, IV_BYTES);
      byte[] body = Arrays.copyOfRange(raw, IV_BYTES, raw.length);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
      return new String(cipher.doFinal(body), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("解密失败: " + e.getMessage(), e);
    }
  }

  public static boolean constantTimeEquals(String a, String b) {
    if (a == null || b == null) {
      return false;
    }
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }
}
