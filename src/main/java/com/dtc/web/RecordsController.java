package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.PublicDemoService;
import com.dtc.core.RecordsService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** routes/records.js (what the HTML's sync layer uses) and routes/publicDemo.js. */
@RestController
public class RecordsController {
    private final RecordsService records;
    private final PublicDemoService demo;

    public RecordsController(RecordsService records, PublicDemoService demo) {
        this.records = records;
        this.demo = demo;
    }

    @GetMapping({"/api/records", "/api/records/"})
    public ResponseEntity<Object> all(@RequestAttribute(Http.USER) AuthUser me) {
        return Http.send(records.listAll(me));
    }

    @GetMapping("/api/records/{collection}")
    public ResponseEntity<Object> list(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String collection,
                                       @RequestParam(required = false) String includeDeleted) {
        return Http.send(records.list(me, collection, includeDeleted));
    }

    @PutMapping("/api/records/{collection}/sync")
    public ResponseEntity<Object> sync(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String collection,
                                       HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(records.sync(me, collection, Http.body(req, raw)));
    }

    // Stage K -- the database is the master copy
    @GetMapping("/api/records/state")
    public ResponseEntity<Object> state(@RequestAttribute(Http.USER) AuthUser me) {
        return Http.send(records.state(me));
    }

    @GetMapping("/api/records/changes")
    public ResponseEntity<Object> changes(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String since) {
        return Http.send(records.changes(me, since));
    }

    @PutMapping("/api/records/{collection}/commit")
    public ResponseEntity<Object> commit(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String collection,
                                         HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(records.commit(me, collection, Http.body(req, raw)));
    }

    @PostMapping("/api/public/demo-requests")
    public ResponseEntity<Object> demoRequest(HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(demo.create(Http.body(req, raw), Http.caller(req), req.getHeader("Authorization")));
    }
}
