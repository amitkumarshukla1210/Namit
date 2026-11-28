package com.dtc.web;

import com.dtc.core.DotEnv;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the Node backend's .env (database password, JWT_SECRET, ...) so both
 * servers share ONE settings file -- nothing is copied, nothing is printed.
 * Windows environment variables still win over the file, exactly as with Node.
 */
public class DotEnvPostProcessor implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String file = environment.getProperty("DTC_ENV_FILE");
        Path p = (file == null || file.isBlank())
                ? Path.of(AppPaths.backendDirSetting(environment.getProperty("DTC_BACKEND_DIR")), ".env")
                : Path.of(file);
        if (!Files.isRegularFile(p)) {
            System.out.println("Note: settings file " + p + " not found -- using environment variables and defaults.");
            return;
        }
        try {
            Map<String, Object> values = new LinkedHashMap<>();
            DotEnv.load(p).forEach((k, v) -> {
                if (!v.isEmpty()) values.put(k, v); // an empty value means "use the default", as with Node's "x || default"
            });
            environment.getPropertySources().addLast(new MapPropertySource("node-backend-dotenv", values));
            System.out.println("Settings read from " + p + " (" + values.size() + " values, not shown).");
        } catch (Exception e) {
            throw new IllegalStateException("Could not read settings file " + p + ": " + e.getMessage(), e);
        }
    }
}
