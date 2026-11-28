package com.dtc.web;

import com.dtc.core.ApprovalsService;
import com.dtc.core.AuthUser;
import com.dtc.core.RmPricingService;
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

/** routes/approvals.js, routes/priceApprovals.js and routes/rmPricing.js. */
@RestController
public class ApprovalsController {
    private final ApprovalsService approvals;
    private final RmPricingService pricing;

    public ApprovalsController(ApprovalsService approvals, RmPricingService pricing) {
        this.approvals = approvals;
        this.pricing = pricing;
    }

    // ---- /api/approval-requests (Part Price Approval) ----

    @GetMapping({"/api/approval-requests", "/api/approval-requests/"})
    public ResponseEntity<Object> list(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String costingLineId,
                                       @RequestParam(required = false) String status) {
        return Http.send(approvals.list(me, costingLineId, status));
    }

    @GetMapping("/api/approval-requests/{id}")
    public ResponseEntity<Object> get(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(approvals.get1(me, id));
    }

    @PostMapping({"/api/approval-requests", "/api/approval-requests/"})
    public ResponseEntity<Object> create(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                         @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.create(me, Http.body(req, raw)));
    }

    @PostMapping("/api/approval-requests/{id}/decide")
    public ResponseEntity<Object> decide(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                         HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.decide(me, id, Http.body(req, raw)));
    }

    @PutMapping("/api/approval-requests/{id}/enabled")
    public ResponseEntity<Object> enabled(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                          HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.setEnabled(me, id, Http.body(req, raw)));
    }

    // ---- /api/price-approvals (RM Price Approval) ----

    @GetMapping({"/api/price-approvals", "/api/price-approvals/"})
    public ResponseEntity<Object> listPrice(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String materialId,
                                            @RequestParam(required = false) String status) {
        return Http.send(approvals.listPrice(me, materialId, status));
    }

    @GetMapping("/api/price-approvals/{id}")
    public ResponseEntity<Object> getPrice(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(approvals.getPrice(me, id));
    }

    @PostMapping({"/api/price-approvals", "/api/price-approvals/"})
    public ResponseEntity<Object> createPrice(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                              @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.createPrice(me, Http.body(req, raw)));
    }

    @PostMapping("/api/price-approvals/{id}/decide")
    public ResponseEntity<Object> decidePrice(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                              HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.decidePrice(me, id, Http.body(req, raw)));
    }

    @PostMapping("/api/price-approvals/{id}/resubmit")
    public ResponseEntity<Object> resubmitPrice(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(approvals.resubmitPrice(me, id, Http.body(req, raw)));
    }

    // ---- RM Base Rate ----

    @GetMapping("/api/master-costings")
    public ResponseEntity<Object> masterCostings(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String materialId) {
        return Http.send(pricing.listMasterCostings(me, materialId));
    }

    @PostMapping("/api/master-costings")
    public ResponseEntity<Object> createMasterCosting(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                      @RequestBody(required = false) byte[] raw) {
        return Http.send(pricing.createMasterCosting(me, Http.body(req, raw)));
    }

    @GetMapping("/api/price-revisions")
    public ResponseEntity<Object> priceRevisions(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String materialId) {
        return Http.send(pricing.listPriceRevisions(me, materialId));
    }

    @PostMapping("/api/price-revisions")
    public ResponseEntity<Object> createPriceRevision(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                      @RequestBody(required = false) byte[] raw) {
        return Http.send(pricing.createPriceRevision(me, Http.body(req, raw)));
    }

    @GetMapping("/api/live-rates")
    public ResponseEntity<Object> liveRates(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String materialId) {
        return Http.send(pricing.listLiveRates(me, materialId));
    }

    @PutMapping("/api/live-rates")
    public ResponseEntity<Object> putLiveRate(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                              @RequestBody(required = false) byte[] raw) {
        return Http.send(pricing.putLiveRate(me, Http.body(req, raw)));
    }

    @GetMapping("/api/forex-history")
    public ResponseEntity<Object> forex(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String currencyPair) {
        return Http.send(pricing.listForex(me, currencyPair));
    }

    @PutMapping("/api/forex-history")
    public ResponseEntity<Object> putForex(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                           @RequestBody(required = false) byte[] raw) {
        return Http.send(pricing.putForex(me, Http.body(req, raw)));
    }
}
