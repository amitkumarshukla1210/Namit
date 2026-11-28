package com.dtc.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * routes/attachments.js -- attachment metadata in the database, the file
 * itself on disk under ATTACHMENTS_DIR/<companyId>/<costingLineId>/.
 */
public final class AttachmentsService {

    /** The uploaded "file" part (multer's req.file). */
    public interface Upload {
        String originalName();

        long size();

        String contentType();

        void saveTo(Path target) throws IOException;
    }

    /** A stored file to send back (res.download). */
    public record StoredFile(Path path, String fileName) {}

    private final Db db;
    private final Path attachmentsDir;

    public AttachmentsService(Db db, Path attachmentsDir) {
        this.db = db;
        this.attachmentsDir = attachmentsDir;
    }

    public ApiResult upload(AuthUser me, String lineId, JsonNode fieldKey, JsonNode legacyBlobKey, Upload file) throws IOException {
        if (!Js.truthy(fieldKey)) {
            throw new ApiError(400, "fieldKey is required (e.g. attach3d, attach2d, attachTech, attachOther).");
        }
        if (file == null) throw new ApiError(400, "No file uploaded (expected multipart field \"file\").");
        if (db.query("SELECT costing_line_id FROM costing_lines WHERE costing_line_id = $1 AND company_id = $2",
                lineId, me.companyId()).first() == null) {
            throw new ApiError(404, "Costing line not found.");
        }
        // Same place and name pattern as before: <dir>/<companyId>/<lineId>/<timestamp>_<original name>.
        // Only the last part of the original name is used, so a name can never point outside the folder.
        String original = file.originalName() == null ? "" : file.originalName();
        String safeName = original.replaceAll("^.*[\\\\/]", "");
        Path dir = attachmentsDir.resolve(me.companyId().asText()).resolve(lineId);
        Files.createDirectories(dir);
        Path target = dir.resolve(System.currentTimeMillis() + "_" + safeName);
        file.saveTo(target);
        Db.Row r = db.query(
                "INSERT INTO attachments (costing_line_id, field_key, file_name, file_size, mime_type, storage_path, legacy_blob_key, uploaded_by)\n"
                        + "       VALUES ($1,$2,$3,$4,$5,$6,$7,$8) RETURNING *",
                lineId, fieldKey, original, file.size(), file.contentType(), target.toString(),
                Js.or(legacyBlobKey, null), me.who()).first();
        return ApiResult.created(r);
    }

    public ApiResult list(AuthUser me, String lineId) {
        return ApiResult.ok(db.query(
                "SELECT a.attachment_id, a.field_key, a.file_name, a.file_size, a.mime_type, a.uploaded_by, a.uploaded_on\n"
                        + "       FROM attachments a\n"
                        + "       JOIN costing_lines cl ON cl.costing_line_id = a.costing_line_id\n"
                        + "       WHERE a.costing_line_id = $1 AND cl.company_id = $2\n"
                        + "       ORDER BY a.uploaded_on", lineId, me.companyId()).rows());
    }

    public StoredFile file(AuthUser me, String attachmentId) {
        Db.Row att = db.query(
                "SELECT a.* FROM attachments a\n"
                        + "       JOIN costing_lines cl ON cl.costing_line_id = a.costing_line_id\n"
                        + "       WHERE a.attachment_id = $1 AND cl.company_id = $2", attachmentId, me.companyId()).first();
        if (att == null) throw new ApiError(404, "Attachment not found.");
        Path p = Path.of(att.str("storage_path"));
        if (!Files.exists(p)) throw new ApiError(410, "File is recorded but missing from disk storage.");
        return new StoredFile(p, att.str("file_name"));
    }

    public ApiResult delete(AuthUser me, String attachmentId) {
        Db.Row r = db.query(
                "DELETE FROM attachments a USING costing_lines cl\n"
                        + "       WHERE a.attachment_id = $1 AND a.costing_line_id = cl.costing_line_id AND cl.company_id = $2\n"
                        + "       RETURNING a.storage_path", attachmentId, me.companyId()).first();
        if (r == null) throw new ApiError(404, "Attachment not found.");
        try {
            Files.deleteIfExists(Path.of(r.str("storage_path")));
        } catch (Exception ignore) {
            // best-effort; the metadata row is already gone either way
        }
        ObjectNode out = Json.object();
        out.put("ok", true);
        return ApiResult.ok(out);
    }
}
