package com.dtc.web;

import com.dtc.core.Env;

import java.nio.file.Path;

/**
 * Where things are on disk -- the same places the Node backend uses.
 * DTC_BACKEND_DIR is the Node backend folder (holds .env, db\schema.sql, db\migrations).
 */
public record AppPaths(Path backendDir, Path appHtml, Path overviewVideo, Path attachmentsDir, Path nodeDbDir) {

    public static final String DEFAULT_BACKEND_DIR = "D:/Project/Software/Database/backend/backend";

    public static String backendDirSetting(String fromEnv) {
        return fromEnv == null || fromEnv.isBlank() ? DEFAULT_BACKEND_DIR : fromEnv;
    }

    public static AppPaths from(Env env) {
        Path backend = Path.of(backendDirSetting(env.get("DTC_BACKEND_DIR"))).toAbsolutePath().normalize();
        // server.js: path.resolve(__dirname, '..', '..', '..', 'Design to Cost.html')
        Path html = env.or("APP_HTML", null) != null ? backend.resolve(env.get("APP_HTML"))
                : backend.resolve("../../../Design to Cost.html");
        // server.js: path.resolve(__dirname, '..', '..', '..', '..', 'PPT and video', 'Design_to_Cost_Platform.mp4')
        Path video = env.or("OVERVIEW_VIDEO", null) != null ? backend.resolve(env.get("OVERVIEW_VIDEO"))
                : backend.resolve("../../../../PPT and video/Design_to_Cost_Platform.mp4");
        // attachments.js: path.resolve(ATTACHMENTS_DIR || './uploads'), relative to the Node backend folder
        Path uploads = backend.resolve(env.or("ATTACHMENTS_DIR", "./uploads"));
        // DTC_DB_DIR: the database files (schema.sql, migrations) of the installed version, set by the Launcher.
        // Without it the Node backend's own db folder is used, as before.
        Path db = env.or("DTC_DB_DIR", null) != null ? Path.of(env.get("DTC_DB_DIR")).toAbsolutePath() : backend.resolve("db");
        return new AppPaths(backend, html.normalize(), video.normalize(), uploads.normalize(), db.normalize());
    }
}
