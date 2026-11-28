package com.dtc.web;

import com.dtc.core.AttachmentsService;
import com.dtc.core.AuthUser;
import com.dtc.core.CostingLinesService;
import com.dtc.core.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** routes/costingLines.js and routes/attachments.js. */
@RestController
public class CostingController {
    private final CostingLinesService lines;
    private final AttachmentsService attachments;

    public CostingController(CostingLinesService lines, AttachmentsService attachments) {
        this.lines = lines;
        this.attachments = attachments;
    }

    @GetMapping({"/api/costing-lines", "/api/costing-lines/"})
    public ResponseEntity<Object> list(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String register,
                                       @RequestParam(required = false) String includeDeleted) {
        return Http.send(lines.list(me, register, includeDeleted));
    }

    @GetMapping("/api/costing-lines/{id}")
    public ResponseEntity<Object> get(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(lines.get1(me, id));
    }

    @PostMapping({"/api/costing-lines", "/api/costing-lines/"})
    public ResponseEntity<Object> create(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) {
        return Http.send(lines.create(me, Http.body(req, raw)));
    }

    @PutMapping("/api/costing-lines/{id}")
    public ResponseEntity<Object> update(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                         HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(lines.update(me, id, Http.body(req, raw)));
    }

    @DeleteMapping("/api/costing-lines/{id}")
    public ResponseEntity<Object> delete(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(lines.delete(me, id));
    }

    @PostMapping("/api/costing-lines/{id}/breakdowns")
    public ResponseEntity<Object> createBreakdown(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                  HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(lines.createBreakdown(me, id, Http.body(req, raw)));
    }

    @GetMapping("/api/costing-lines/{id}/breakdowns")
    public ResponseEntity<Object> breakdowns(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(lines.listBreakdowns(me, id));
    }

    // ---- attachments ----

    private static JsonNode text(String v) {
        return v == null ? MissingNode.getInstance() : TextNode.valueOf(v);
    }

    /** multipart/form-data: file (the file), fieldKey, legacyBlobKey -- 50 MB per file. */
    @PostMapping("/api/costing-lines/{id}/attachments")
    public ResponseEntity<Object> upload(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                         HttpServletRequest req) throws IOException {
        MultipartHttpServletRequest multipart = WebUtils.getNativeRequest(req, MultipartHttpServletRequest.class);
        if (multipart == null) {
            // not a file upload: Node would still read a JSON body's fieldKey before saying "no file"
            JsonNode body = Json.parseBody(req.getContentType(), req.getInputStream().readAllBytes());
            return Http.send(attachments.upload(me, id, body.path("fieldKey"), body.path("legacyBlobKey"), null));
        }
        MultipartFile f = multipart.getFile("file");
        AttachmentsService.Upload upload = f == null ? null : new AttachmentsService.Upload() {
            @Override public String originalName() { return f.getOriginalFilename(); }
            @Override public long size() { return f.getSize(); }
            @Override public String contentType() { return f.getContentType() == null ? "application/octet-stream" : f.getContentType(); }
            @Override public void saveTo(Path target) throws IOException { f.transferTo(target); }
        };
        return Http.send(attachments.upload(me, id, text(multipart.getParameter("fieldKey")),
                text(multipart.getParameter("legacyBlobKey")), upload));
    }

    @GetMapping("/api/costing-lines/{id}/attachments")
    public ResponseEntity<Object> listAttachments(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(attachments.list(me, id));
    }

    @GetMapping("/api/attachments/{attachmentId}/file")
    public ResponseEntity<Resource> download(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String attachmentId) {
        AttachmentsService.StoredFile f = attachments.file(me, attachmentId);
        String name = f.fileName();
        boolean ascii = name.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
        ContentDisposition cd = ascii
                ? ContentDisposition.attachment().filename(name).build()
                : ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build();
        MediaType type = MediaTypeFactory.getMediaType(f.path().getFileName().toString()).orElse(MediaType.APPLICATION_OCTET_STREAM);
        return ResponseEntity.ok()
                .header("Content-Disposition", cd.toString())
                .contentType(type)
                .body(new FileSystemResource(f.path()));
    }

    @DeleteMapping("/api/attachments/{attachmentId}")
    public ResponseEntity<Object> deleteAttachment(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String attachmentId) {
        return Http.send(attachments.delete(me, attachmentId));
    }
}
