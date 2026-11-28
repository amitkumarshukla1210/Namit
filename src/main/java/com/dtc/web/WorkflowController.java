package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.NumberService;
import com.dtc.core.SubmitService;
import com.dtc.core.WorkflowService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Stage L: approval decisions are taken on the server (see WorkflowService). */
@RestController
public class WorkflowController {
    private final WorkflowService workflow;
    private final NumberService numbers;
    private final SubmitService submits;
    private final com.dtc.core.costing.ProvisionalScan provisionals;

    public WorkflowController(WorkflowService workflow, NumberService numbers, SubmitService submits, com.dtc.core.costing.ProvisionalScan provisionals) {
        this.workflow = workflow;
        this.numbers = numbers;
        this.submits = submits;
        this.provisionals = provisionals;
    }

    /** Stage N: an Import from Excel -- everything it saves, in one transaction (needs Upload Data). */
    @PostMapping("/api/records/import")
    public ResponseEntity<Object> importSets(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                             @RequestBody(required = false) byte[] raw) {
        return Http.send(submits.importSets(me, Http.body(req, raw)));
    }

    /** Stage M3: "Check Data Changes" -- provisional certificates raised by the server. */
    @PostMapping("/api/workflow/provisionals")
    public ResponseEntity<Object> provisionals(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                               @RequestBody(required = false) byte[] raw) {
        return Http.send(provisionals.scan(me, Http.body(req, raw)));
    }

    /** Stage M2: every Submit / Price Change Request / Send for Approval, in one transaction. */
    @PostMapping("/api/workflow/submit")
    public ResponseEntity<Object> submit(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) {
        return Http.send(submits.submit(me, Http.body(req, raw)));
    }

    /** Stage M1: Price / Cost Revision numbers, RM short codes and RFQ numbers issued by the server. */
    @PostMapping("/api/workflow/number")
    public ResponseEntity<Object> number(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) {
        return Http.send(numbers.number(me, Http.body(req, raw)));
    }

    @PostMapping("/api/workflow/rm/decide")
    public ResponseEntity<Object> rm(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                     @RequestBody(required = false) byte[] raw) {
        return Http.send(workflow.rmDecide(me, Http.body(req, raw)));
    }

    @PostMapping("/api/workflow/rmcode/decide")
    public ResponseEntity<Object> rmCode(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) {
        return Http.send(workflow.rmCodeDecide(me, Http.body(req, raw)));
    }

    @PostMapping("/api/workflow/part/decide")
    public ResponseEntity<Object> part(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                       @RequestBody(required = false) byte[] raw) {
        return Http.send(workflow.partDecide(me, Http.body(req, raw)));
    }
}
