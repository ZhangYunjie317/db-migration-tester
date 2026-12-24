package com.dbmigration.tester;

import com.dbmigration.tester.config.DataDirInitializer;
import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.security.AppSecurityFilter;
import java.util.ArrayList;
import java.util.List;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;

@SpringBootApplication
@MapperScan("com.dbmigration.tester.mapper")
public class MigrationTesterApplication {

    public static void main(String[] args) throws Exception {
        String[] safeArgs = args == null ? new String[0] : args;
        List<String> springArgs = translateCliArgs(safeArgs);

        DataDirInitializer.prepareDataDir(safeArgs);

        SpringApplication app = new SpringApplication(MigrationTesterApplication.class);
        app.addInitializers(new DataDirInitializer());
        ConfigurableApplicationContext ctx =
                app.run(springArgs.toArray(new String[0]));

        Environment env = ctx.getEnvironment();
        MigrationProperties props = ctx.getBean(MigrationProperties.class);
        AppSecurityFilter securityFilter = ctx.getBean(AppSecurityFilter.class);

        String version = env.getProperty("migration.version", "0.3.0");
        String host = env.getProperty("server.address", "0.0.0.0");
        String port = env.getProperty("local.server.port");
        if (port == null || port.trim().isEmpty()) {
            port = env.getProperty("server.port", "8080");
        }
        String dataRoot = env.getProperty("migration.data.resolved");
        if (dataRoot == null || dataRoot.trim().isEmpty()) {
            dataRoot = System.getProperty("migration.data.resolved",
                    env.getProperty("migration.data-dir", "migration-data"));
        }

        System.out.println(
                "DB Migration Tester "
                        + version
                        + " | http://"
                        + host
                        + ":"
                        + port
                        + " | data: "
                        + dataRoot);

        if (securityFilter.isTokenRequired()) {
            String token = securityFilter.getEffectiveToken();
            System.out.println("访问令牌已启用 (Shared Token): " + token);
        }
    }

    static List<String> translateCliArgs(String[] args) {
        List<String> mapped = new ArrayList<String>();
        boolean bindExplicit = false;

        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            if (arg.startsWith("--port=")) {
                String portVal = arg.substring(7).trim();
                int portNum;
                try {
                    portNum = Integer.parseInt(portVal);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("无效端口: " + portVal);
                }
                if (portNum < 1 || portNum > 65535) {
                    throw new IllegalArgumentException("端口超出范围 (1-65535): " + portNum);
                }
                mapped.add("--server.port=" + portNum);
            } else if (arg.startsWith("--bind=")) {
                bindExplicit = true;
                mapped.add("--server.address=" + arg.substring(7).trim());
            } else if ("--shared".equals(arg)) {
                mapped.add("--migration.shared=true");
            } else if (arg.startsWith("--shared-token=")) {
                mapped.add("--migration.shared-token=" + arg.substring(15));
            } else if (arg.startsWith("--allowed-roots=")) {
                mapped.add("--migration.allowed-roots=" + arg.substring(16));
            } else {
                if (arg.startsWith("--server.address=")) {
                    bindExplicit = true;
                }
                mapped.add(arg);
            }
        }

        if (!bindExplicit) {
            mapped.add("--server.address=0.0.0.0");
        }
        return mapped;
    }
}
