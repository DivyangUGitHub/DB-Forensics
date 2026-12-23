package io.dbforensics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Deterministic root-cause reports. Generating one reads stored evidence only; it never contacts the monitored database. */
@RestController
@RequestMapping("/api/v1")
class ReportController {
    private final ReportService service;
    private final Tenants tenants;

    ReportController(ReportService service, Tenants tenants) { this.service = service; this.tenants = tenants; }

    @Policy.Requires("report.create")

    @PostMapping("/incidents/{id}/reports")
    ResponseEntity<String> generate(@PathVariable UUID id, Authentication a) {
        var r = service.generate(tenants.org(a), UUID.fromString(a.getName()), id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return body(HttpStatus.CREATED, r);
    }

    @Policy.Requires("report.read")

    @GetMapping("/incidents/{id}/reports")
    List<ReportService.Summary> list(@PathVariable UUID id, Authentication a) {
        var l = service.list(tenants.org(a), id);
        if (l == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return l;
    }

    /** The stored report, exactly as hashed, with its checksum re-verified on every read. */
    @Policy.Requires("report.read")
    @GetMapping("/reports/{id}")
    ResponseEntity<String> get(@PathVariable UUID id, Authentication a) {
        var r = service.get(tenants.org(a), id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return body(HttpStatus.OK, r);
    }

    private static ResponseEntity<String> body(HttpStatus status, ReportService.Stored r) {
        var m = new LinkedHashMap<String, Object>();
        m.put("sha256", r.sha256());
        m.put("sha256Ok", EvidenceChain.sha256Hex(r.json()).equals(r.sha256()));
        m.put("report", new EvidenceChain.RawJson(r.json()));
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(EvidenceChain.canonicalJson(m));
    }
}
