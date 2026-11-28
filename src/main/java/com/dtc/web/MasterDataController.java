package com.dtc.web;

import com.dtc.core.AuthUser;
import com.dtc.core.MaterialsService;
import com.dtc.core.SuppliersService;
import jakarta.servlet.http.HttpServletRequest;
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

/** routes/suppliers.js and routes/materials.js. */
@RestController
public class MasterDataController {
    private final SuppliersService suppliers;
    private final MaterialsService materials;

    public MasterDataController(SuppliersService suppliers, MaterialsService materials) {
        this.suppliers = suppliers;
        this.materials = materials;
    }

    // ---- /api/suppliers ----

    @GetMapping({"/api/suppliers", "/api/suppliers/"})
    public ResponseEntity<Object> suppliers(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String includeDeleted) {
        return Http.send(suppliers.list(me, includeDeleted));
    }

    @GetMapping("/api/suppliers/{id}")
    public ResponseEntity<Object> supplier(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(suppliers.get1(me, id));
    }

    @PostMapping({"/api/suppliers", "/api/suppliers/"})
    public ResponseEntity<Object> createSupplier(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                 @RequestBody(required = false) byte[] raw) {
        return Http.send(suppliers.create(me, Http.body(req, raw)));
    }

    @PutMapping("/api/suppliers/by-code/{code}")
    public ResponseEntity<Object> upsertSupplier(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String code,
                                                 HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(suppliers.upsertByCode(me, code, Http.body(req, raw)));
    }

    @PutMapping("/api/suppliers/{id}")
    public ResponseEntity<Object> updateSupplier(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                 HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(suppliers.update(me, id, Http.body(req, raw)));
    }

    @DeleteMapping("/api/suppliers/{id}")
    public ResponseEntity<Object> deleteSupplier(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                 @RequestParam(required = false) String hard) {
        return Http.send(suppliers.delete(me, id, hard));
    }

    // ---- /api/materials ----

    @GetMapping({"/api/materials", "/api/materials/"})
    public ResponseEntity<Object> materials(@RequestAttribute(Http.USER) AuthUser me, @RequestParam(required = false) String includeDeleted) {
        return Http.send(materials.list(me, includeDeleted));
    }

    @PutMapping("/api/materials/sync")
    public ResponseEntity<Object> syncMaterials(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                @RequestBody(required = false) byte[] raw) {
        return Http.send(materials.sync(me, Http.body(req, raw)));
    }

    @GetMapping("/api/materials/{id}")
    public ResponseEntity<Object> material(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id) {
        return Http.send(materials.get1(me, id));
    }

    @PostMapping({"/api/materials", "/api/materials/"})
    public ResponseEntity<Object> createMaterial(@RequestAttribute(Http.USER) AuthUser me, HttpServletRequest req,
                                                 @RequestBody(required = false) byte[] raw) {
        return Http.send(materials.create(me, Http.body(req, raw)));
    }

    @PutMapping("/api/materials/{id}")
    public ResponseEntity<Object> updateMaterial(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                 HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        return Http.send(materials.update(me, id, Http.body(req, raw)));
    }

    @DeleteMapping("/api/materials/{id}")
    public ResponseEntity<Object> deleteMaterial(@RequestAttribute(Http.USER) AuthUser me, @PathVariable String id,
                                                 @RequestParam(required = false) String hard) {
        return Http.send(materials.delete(me, id, hard));
    }
}
