package cn.mcfuyao.reporter.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 模组加载器（Fabric/Forge/NeoForge）共用的配置读写：
 * <ul>
 *   <li>文件：config/fuyaoloadreporter.properties（相对服务端工作目录）</li>
 *   <li>可用系统属性覆盖：fuyao.reporter.config / instanceId / endpoint / token / intervalSeconds</li>
 * </ul>
 * 不依赖任何加载器 API。
 */
public final class ModConfigSupport {
    private ModConfigSupport() {}

    public static ReporterConfig loadAndEnsure(String platform) {
        Path configPath;
        String explicit = System.getProperty("fuyao.reporter.config");
        if (explicit != null && !explicit.trim().isEmpty()) {
            configPath = Paths.get(explicit.trim());
        } else {
            configPath = Paths.get("config", "fuyaoloadreporter.properties");
        }
        ensureFile(configPath, platform);
        Map<String, String> props = readProperties(configPath);
        return ReporterConfig.fromProperties(
                props,
                System.getProperty("fuyao.reporter.instanceId"),
                System.getProperty("fuyao.reporter.endpoint"),
                System.getProperty("fuyao.reporter.token"),
                System.getProperty("fuyao.reporter.intervalSeconds"));
    }

    private static void ensureFile(Path configPath, String platform) {
        try {
            if (Files.exists(configPath)) return;
            Path parent = configPath.getParent();
            if (parent != null) Files.createDirectories(parent);
            String content = "# FuyaoLoadReporter 2.0.1 (" + platform + ")\n"
                    + "# 每个 MC 服必须填写自己的 instance-id，需与调度器 config.json 中的 id 一致（如 id5）\n"
                    + "instance-id=\n"
                    + "endpoint=http://127.0.0.1:18990/api/mc/report\n"
                    + "token=\n"
                    + "interval-seconds=2\n";
            Files.write(configPath, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            System.out.println("[FuyaoLoadReporter] 已生成配置文件：" + configPath.toAbsolutePath());
        } catch (Throwable t) {
            System.err.println("[FuyaoLoadReporter] 生成配置文件失败（继续使用默认值）：" + t.getMessage());
        }
    }

    private static Map<String, String> readProperties(Path configPath) {
        Map<String, String> result = new LinkedHashMap<>();
        if (!Files.exists(configPath)) return result;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(configPath)) {
            p.load(in); // UTF-8 注释/值请避免中文，键为 ASCII
        } catch (IOException e) {
            System.err.println("[FuyaoLoadReporter] 读取配置失败（使用默认值）：" + e.getMessage());
            return result;
        }
        for (String name : p.stringPropertyNames()) {
            result.put(name, p.getProperty(name));
        }
        return result;
    }
}
