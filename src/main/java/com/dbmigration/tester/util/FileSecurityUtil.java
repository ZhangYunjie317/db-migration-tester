package com.dbmigration.tester.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Collections;
import java.util.EnumSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FileSecurityUtil {

  private static final Logger log = LoggerFactory.getLogger(FileSecurityUtil.class);

  private FileSecurityUtil() {}

  public static void restrictToOwner(Path p) {
    if (p == null || !Files.exists(p)) {
      return;
    }
    try {
      PosixFileAttributeView posixView =
          Files.getFileAttributeView(p, PosixFileAttributeView.class);
      if (posixView != null) {
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
        return;
      }

      AclFileAttributeView aclView = Files.getFileAttributeView(p, AclFileAttributeView.class);
      if (aclView != null) {
        UserPrincipal owner = Files.getOwner(p);
        AclEntry entry =
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                .build();
        aclView.setAcl(Collections.singletonList(entry));
        return;
      }

      log.warn("Filesystem does not support POSIX or ACL owner restrictions for path: {}", p);
    } catch (Exception e) {
      log.warn("Failed to restrict file permissions to owner for {}: {}", p, e.getMessage());
    }
  }
}
