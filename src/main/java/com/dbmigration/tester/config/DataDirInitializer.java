package com.dbmigration.tester.config;

import com.dbmigration.tester.util.FileSecurityUtil;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

public class DataDirInitializer
    implements ApplicationContextInitializer<ConfigurableApplicationContext> {

  private static final Logger log = LoggerFactory.getLogger(DataDirInitializer.class);
  public static final String RESOLVED_DATA_DIR_PROPERTY = "migration.data.resolved";

  private static Path lockedRoot;
  private static FileChannel lockChannel;
  private static FileLock dataLock;
  private static boolean shutdownHookRegistered = false;

  @Override
  public void initialize(ConfigurableApplicationContext applicationContext) {
    ConfigurableEnvironment env = applicationContext.getEnvironment();
    String dir = env.getProperty("migration.data-dir");
    if (dir == null || dir.trim().isEmpty()) {
      dir = env.getProperty("migration.data");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getProperty("migration.data-dir");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getProperty("migration.data");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = "migration-data";
    }
    Path resolved = prepareDataDir(Paths.get(dir));
    String forwardSlashPath = toForwardSlash(resolved);
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "migrationDataDirResolved",
                Collections.<String, Object>singletonMap(
                    RESOLVED_DATA_DIR_PROPERTY, forwardSlashPath)));
  }

  public static Path prepareDataDir(String[] args) {
    String dir = resolveDirFromArgs(args);
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getProperty("migration.data-dir");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getProperty("migration.data");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getenv("MIGRATION_DATA_DIR");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = System.getenv("MIGRATION_DATA");
    }
    if (dir == null || dir.trim().isEmpty()) {
      dir = "migration-data";
    }
    return prepareDataDir(Paths.get(dir));
  }

  public static synchronized Path prepareDataDir(Path dataDir) {
    Path normalized = dataDir.toAbsolutePath().normalize();
    try {
      Files.createDirectories(normalized);
      Files.createDirectories(normalized.resolve("drivers"));

      if (lockedRoot != null && lockedRoot.equals(normalized) && dataLock != null && dataLock.isValid()) {
        restrictExistingKey(normalized);
        String forwardSlashPath = toForwardSlash(normalized);
        System.setProperty(RESOLVED_DATA_DIR_PROPERTY, forwardSlashPath);
        return normalized;
      }

      if (lockedRoot != null && !lockedRoot.equals(normalized)) {
        releaseLock();
      }

      Path lockFile = normalized.resolve(".lock");
      FileChannel ch =
          FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      FileLock lock = null;
      try {
        lock = ch.tryLock();
      } catch (OverlappingFileLockException e) {
        closeQuietly(ch);
        throw new IllegalStateException("数据目录已被另一个实例使用", e);
      }
      if (lock == null) {
        closeQuietly(ch);
        throw new IllegalStateException("数据目录已被另一个实例使用");
      }

      lockChannel = ch;
      dataLock = lock;
      lockedRoot = normalized;
      registerShutdownHook();

      restrictExistingKey(normalized);

      String forwardSlashPath = toForwardSlash(normalized);
      System.setProperty(RESOLVED_DATA_DIR_PROPERTY, forwardSlashPath);
      log.info("Initialized data directory at {}", normalized);
      return normalized;
    } catch (IOException e) {
      throw new IllegalStateException("初始化数据目录失败: " + normalized, e);
    }
  }

  public static synchronized void releaseLock() {
    if (dataLock != null) {
      try {
        if (dataLock.isValid()) {
          dataLock.release();
        }
      } catch (IOException e) {
        log.warn("Failed to release data directory lock: {}", e.getMessage());
      } finally {
        dataLock = null;
      }
    }
    if (lockChannel != null) {
      closeQuietly(lockChannel);
      lockChannel = null;
    }
    lockedRoot = null;
  }

  private static void restrictExistingKey(Path root) {
    Path keyFile = root.resolve("local.key");
    if (Files.exists(keyFile)) {
      FileSecurityUtil.restrictToOwner(keyFile);
    }
  }

  private static void registerShutdownHook() {
    if (!shutdownHookRegistered) {
      shutdownHookRegistered = true;
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  new Runnable() {
                    @Override
                    public void run() {
                      releaseLock();
                    }
                  },
                  "migration-data-lock-cleanup"));
    }
  }

  private static String resolveDirFromArgs(String[] args) {
    if (args == null) {
      return null;
    }
    for (String arg : args) {
      if (arg == null) {
        continue;
      }
      if (arg.startsWith("--migration.data-dir=")) {
        return arg.substring("--migration.data-dir=".length());
      }
      if (arg.startsWith("--migration.data=")) {
        return arg.substring("--migration.data=".length());
      }
      if (arg.startsWith("--data=")) {
        return arg.substring("--data=".length());
      }
    }
    return null;
  }

  private static String toForwardSlash(Path path) {
    return path.toString().replace('\\', '/');
  }

  private static void closeQuietly(FileChannel ch) {
    if (ch != null) {
      try {
        ch.close();
      } catch (IOException ignored) {
      }
    }
  }
}
