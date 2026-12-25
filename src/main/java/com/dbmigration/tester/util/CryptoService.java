package com.dbmigration.tester.util;

import com.dbmigration.tester.config.MigrationProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;

@Service
public class CryptoService {

  private static final int KEY_BYTES = 16;
  private static final int IV_BYTES = 12;
  private static final int GCM_TAG_BYTES = 16;
  private static final int GCM_TAG_BITS = GCM_TAG_BYTES * 8;
  private static final int MIN_LEGACY_CIPHERTEXT_BYTES = IV_BYTES + GCM_TAG_BYTES;

  private final MigrationProperties properties;
  private volatile byte[] legacyKey;
  private volatile Path legacyKeyPath;
  private volatile long legacyKeyMtime = -1L;

  public CryptoService(MigrationProperties properties) {
    this.properties = properties;
  }

  public String encrypt(String plaintext) {
    return plaintext == null ? "" : plaintext;
  }

  public String decrypt(String stored) {
    if (stored == null || stored.isEmpty()) {
      return "";
    }
    byte[] k = loadLegacyKeyIfPresent();
    if (k == null) {
      return stored;
    }
    try {
      byte[] raw = Base64.getDecoder().decode(stored);
      if (raw.length < MIN_LEGACY_CIPHERTEXT_BYTES) {
        return stored;
      }
      byte[] iv = Arrays.copyOf(raw, IV_BYTES);
      byte[] body = Arrays.copyOfRange(raw, IV_BYTES, raw.length);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
      return new String(cipher.doFinal(body), StandardCharsets.UTF_8);
    } catch (Exception ignored) {
      return stored;
    }
  }

  private byte[] loadLegacyKeyIfPresent() {
    Path keyPath = properties.getRootPath().resolve("local.key");
    try {
      if (!Files.isRegularFile(keyPath)) {
        this.legacyKey = null;
        this.legacyKeyPath = null;
        this.legacyKeyMtime = -1L;
        return null;
      }
      long mtime = Files.getLastModifiedTime(keyPath).toMillis();
      byte[] cached = this.legacyKey;
      if (cached != null && keyPath.equals(this.legacyKeyPath) && mtime == this.legacyKeyMtime) {
        return cached;
      }
      synchronized (this) {
        if (!Files.isRegularFile(keyPath)) {
          this.legacyKey = null;
          this.legacyKeyPath = null;
          this.legacyKeyMtime = -1L;
          return null;
        }
        mtime = Files.getLastModifiedTime(keyPath).toMillis();
        if (this.legacyKey != null
            && keyPath.equals(this.legacyKeyPath)
            && mtime == this.legacyKeyMtime) {
          return this.legacyKey;
        }
        byte[] loaded = Files.readAllBytes(keyPath);
        if (loaded.length != KEY_BYTES) {
          return null;
        }
        this.legacyKey = loaded;
        this.legacyKeyPath = keyPath;
        this.legacyKeyMtime = mtime;
        return loaded;
      }
    } catch (IOException e) {
      return null;
    }
  }
}
