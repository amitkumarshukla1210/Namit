package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.costing.CostingService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Milestone 2: the Part Cost engine on the server (sign-in required, like every /api route). */
@RestController
public class CostingCalcController {
    private final CostingService costing;

    public CostingCalcController(CostingService costing) {
        this.costing = costing;
    }

    @PostMapping("/api/costing/part-cost")
    public ResponseEntity<Object> calc(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                       @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.calc(me, Http.body(req, raw)));
    }

    @PostMapping("/api/costing/part-cost/batch")
    public ResponseEntity<Object> batch(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                        @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.batch(me, Http.body(req, raw)));
    }

    @PostMapping("/api/costing/rm-rows")
    public ResponseEntity<Object> rmRows(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmRows(me, Http.body(req, raw)));
    }

        @PostMapping("/api/costing/approval-impact")
    public ResponseEntity<Object> approvalImpact(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                 @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.approvalImpact(me, Http.body(req, raw)));
    }

    /** Stage Q: the Deep Dive charts of the product pages, from the database. */
    @PostMapping("/api/products/deep-dive")
    public ResponseEntity<Object> deepDive(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                           @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.deepDive(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/latest-impact")
    public ResponseEntity<Object> rmLatest(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                           @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmLatestImpact(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/approval-impact")
    public ResponseEntity<Object> rmApproval(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                             @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmApprovalImpact(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/product-report")
    public ResponseEntity<Object> rmProductReport(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                  @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmProductReport(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/approval-bom")
    public ResponseEntity<Object> rmApprovalBom(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmApprovalBom(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/bom-cost")
    public ResponseEntity<Object> rmBomCost(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                            @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmBomCost(me, Http.body(req, raw)));
    }

    // V8 (Amit, 2026-11-09): the GHG chain of a raw material
    @PostMapping("/api/rm/ghg")
    public ResponseEntity<Object> rmGhg(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                        @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmGhg(me, Http.body(req, raw)));
    }

    @PostMapping("/api/rm/sheet")
    public ResponseEntity<Object> rmSheet(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                          @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.rmSheet(me, Http.body(req, raw)));
    }

    @PostMapping("/api/master/calc")
    public ResponseEntity<Object> masterCalc(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                             @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.masterCalc(me, Http.body(req, raw)));
    }

    @PostMapping("/api/costing/figures")
    public ResponseEntity<Object> figures(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                          @RequestBody(required = false) byte[] raw) throws Exception {
        return Http.send(costing.figures(me, Http.body(req, raw)));
    }
}
