package com.dbmigration.tester;

import com.dbmigration.tester.config.DataDirInitializer;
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
        ConfigurableApplicationContext ctx =
                app.run(springArgs.toArray(new String[0]));

        Environment env = ctx.getEnvironment();

        String version = env.getProperty("migration.version", "0.10.0");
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
    }

    static List<String> translateCliArgs(String[] args) {
        List<String> mapped = new ArrayList<String>();
        boolean bindExplicit = false;
        boolean dataDirExplicit = false;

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
            } else if (arg.startsWith("--migration.data-dir=")) {
                String dataVal = arg.substring("--migration.data-dir=".length()).trim();
                if (!dataVal.isEmpty() && !dataDirExplicit) {
                    dataDirExplicit = true;
                    mapped.add("--migration.data-dir=" + dataVal);
                }
            } else if (arg.startsWith("--migration.data=")) {
                String dataVal = arg.substring("--migration.data=".length()).trim();
                if (!dataVal.isEmpty() && !dataDirExplicit) {
                    dataDirExplicit = true;
                    mapped.add("--migration.data-dir=" + dataVal);
                }
            } else if (arg.startsWith("--data=")) {
                String dataVal = arg.substring("--data=".length()).trim();
                if (!dataVal.isEmpty() && !dataDirExplicit) {
                    dataDirExplicit = true;
                    mapped.add("--migration.data-dir=" + dataVal);
                }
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
