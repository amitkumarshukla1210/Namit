package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.costing.ProductBomService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Costing > Product Report > Product BOM Data (2026-10-18): the table, its import, delete and "bring in from H. Machine BOM". */
@RestController
public class ProductBomController {
    private final ProductBomService bom;

    public ProductBomController(ProductBomService bom) {
        this.bom = bom;
    }

    @PostMapping("/api/products/bom")
    public ResponseEntity<Object> call(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                       @RequestBody(required = false) byte[] raw) {
        return Http.send(bom.call(me, Http.body(req, raw)));
    }
}
